package at.ourproject.routes

import at.ourproject.services.RegisterService
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpMethod, HttpMethods, HttpRequest, HttpResponse, StatusCodes}
import org.apache.pekko.http.scaladsl.server.Directives._
import org.apache.pekko.http.scaladsl.server.Route
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import java.io.{DataInputStream, DataOutputStream}
import java.net.{InetAddress, ServerSocket, Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.{Duration, DurationInt}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters._
import scala.util.Try

// The routes are bound on 127.0.0.1:0 and called over HTTP, the same way a probe calls them.
class HealthRoutesSpec extends AnyWordSpecLike with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit("HealthRoutesSpec", ConfigFactory.load())
  private implicit val system: ActorSystem[Nothing] = testKit.system
  private implicit val ec: ExecutionContext = system.executionContext
  private val sockets = ListBuffer[java.io.Closeable]()

  override def afterAll(): Unit = {
    sockets.foreach(s => Try(s.close()))
    testKit.shutdownTestKit()
  }

  private def bind(route: Route): Int =
    Await.result(Http().newServerAt("127.0.0.1", 0).bind(route), 10.seconds).localAddress.getPort

  private def request(port: Int, uri: String, method: HttpMethod = HttpMethods.GET): Future[(HttpResponse, String)] =
    Http().singleRequest(HttpRequest(method = method, uri = s"http://127.0.0.1:$port$uri")).flatMap { response =>
      response.entity.toStrict(5.seconds).map(e => (response, e.data.utf8String))
    }

  private def call(route: Route, uri: String, method: HttpMethod = HttpMethods.GET): (HttpResponse, String) =
    Await.result(request(bind(route), uri, method), 10.seconds)

  // A local TCP server: `answer` decides what happens with an accepted connection.
  private def tcpServer(answer: Socket => Unit): Int = {
    val server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress)
    sockets += server
    val t = new Thread(() => while (!server.isClosed) Try(server.accept()).foreach { s => sockets += s; answer(s) })
    t.setDaemon(true)
    t.start()
    server.getLocalPort
  }

  // Answers like a Postgres server without a free connection slot: declines SSL/GSS encryption, reads the startup
  // message and sends a FATAL ErrorResponse with SQLSTATE 53300.
  private def tooManyConnections(s: Socket): Unit = {
    val in = new DataInputStream(s.getInputStream)
    val out = new DataOutputStream(s.getOutputStream)
    var length = in.readInt()
    var code = in.readInt()
    while (code == 80877103 || code == 80877104) { // SSLRequest, GSSENCRequest
      out.writeByte('N'); out.flush()
      length = in.readInt(); code = in.readInt()
    }
    in.readFully(new Array[Byte](length - 8))
    val fields = Seq("SFATAL", "VFATAL", "C53300", "Msorry, too many clients already")
      .map(f => f.getBytes(StandardCharsets.UTF_8) :+ 0.toByte).reduce(_ ++ _) :+ 0.toByte
    out.writeByte('E'); out.writeInt(4 + fields.length); out.write(fields); out.flush()
  }

  private def pingProperties(port: Int) = ConfigFactory.parseString(
    s"""serverName = "127.0.0.1", portNumber = "$port", databaseName = "none", user = "none", password = "none"""")

  private def causes(t: Throwable): List[Throwable] = Iterator.iterate(t)(_.getCause).takeWhile(_ != null).toList

  private def elapsedMillis[T](f: => T): (Try[T], Long) = {
    val start = System.nanoTime
    val result = Try(f)
    (result, (System.nanoTime - start) / 1000000)
  }

  "GET /healthz" should {
    "answer 200 ok without a token and without asking the database" in {
      val checks = new AtomicInteger()
      val routes = new HealthRoutes(() => { checks.incrementAndGet(); Future.failed(new RuntimeException("db down")) })
      val (response, body) = call(routes.route, "/healthz")
      response.status shouldBe StatusCodes.OK
      response.entity.contentType shouldBe ContentTypes.`text/plain(UTF-8)`
      body shouldBe "ok"
      checks.get shouldBe 0
    }
  }

  "GET /readyz" should {
    "answer 200 ok when the database check succeeds" in {
      val (response, body) = call(new HealthRoutes(() => Future.successful(1)).route, "/readyz")
      response.status shouldBe StatusCodes.OK
      body shouldBe "ok"
    }

    "answer 503 unavailable without the error text when the database check fails" in {
      val routes = new HealthRoutes(() => Future.failed(new RuntimeException("connection to db-host-17 refused")))
      val (response, body) = call(routes.route, "/readyz")
      response.status shouldBe StatusCodes.ServiceUnavailable
      body shouldBe "unavailable"
    }

    "answer 503 when the database check throws instead of returning a failed future" in {
      val (response, body) = call(new HealthRoutes(() => throw new IllegalStateException("pool closed")).route, "/readyz")
      response.status shouldBe StatusCodes.ServiceUnavailable
      body shouldBe "unavailable"
    }

    "answer 503 when the database check does not answer within the timeout" in {
      val routes = new HealthRoutes(() => Promise[Int]().future, timeout = 200.millis)
      val (response, body) = call(routes.route, "/readyz")
      response.status shouldBe StatusCodes.ServiceUnavailable
      body shouldBe "unavailable"
    }

    "run one check for concurrent callers and share its result" in {
      val checks = new AtomicInteger()
      val result = Promise[Int]()
      val routes = new HealthRoutes(() => { checks.incrementAndGet(); result.future }, timeout = 10.seconds)
      // counts the calls that have asked for the check; the check answers only after all four have (four: the client's
      // connection pool holds four connections per host, a fifth call would wait for the first answer)
      val asked = new CountDownLatch(4)
      val counted: Route = ctx => { val r = routes.route(ctx); asked.countDown(); r }
      val port = bind(counted)
      val answers = Future.sequence((1 to 4).map(_ => request(port, "/readyz")))
      asked.await(10, TimeUnit.SECONDS) shouldBe true
      result.success(1)
      Await.result(answers, 10.seconds).map(_._1.status).distinct shouldBe Seq(StatusCodes.OK)
      checks.get shouldBe 1
    }

    "reuse a result younger than a second and check again after that" in {
      val checks = new AtomicInteger()
      val clock = new AtomicLong()
      val port = bind(new HealthRoutes(() => { checks.incrementAndGet(); Future.successful(1) }, now = () => clock.get).route)
      Await.result(request(port, "/readyz"), 10.seconds)
      clock.addAndGet(999.millis.toNanos)
      Await.result(request(port, "/readyz"), 10.seconds)
      checks.get shouldBe 1
      clock.addAndGet(1.millis.toNanos)
      Await.result(request(port, "/readyz"), 10.seconds)
      checks.get shouldBe 2
    }
  }

  "GET /readyz while the previous ping still runs" should {
    // the check answers from the queue, one entry per call; no reuse window, every call checks again
    def routesWith(results: Future[Any]*): Int = {
      val queue = new java.util.concurrent.ConcurrentLinkedQueue[Future[Any]](results.asJava)
      bind(new HealthRoutes(() => queue.poll(), reuseFor = Duration.Zero).route)
    }
    def status(port: Int) = Await.result(request(port, "/readyz"), 10.seconds)._1.status
    val busy = Future.failed(new HealthRoutes.PingStillRunning)

    "answer 200 when the last ping succeeded" in {
      val port = routesWith(Future.successful(1), busy)
      status(port) shouldBe StatusCodes.OK
      status(port) shouldBe StatusCodes.OK
    }

    "answer 200 when the last ping was refused with 53300" in {
      val port = routesWith(Future.failed(new java.sql.SQLException("too many", "53300")), busy)
      status(port) shouldBe StatusCodes.OK
      status(port) shouldBe StatusCodes.OK
    }

    "answer 503 when the last ping failed" in {
      val port = routesWith(Future.failed(new RuntimeException("down")), busy)
      status(port) shouldBe StatusCodes.ServiceUnavailable
      status(port) shouldBe StatusCodes.ServiceUnavailable
    }

    "answer 503 when there is no result yet" in {
      status(routesWith(busy)) shouldBe StatusCodes.ServiceUnavailable
    }
  }

  "the Postgres ping" should {
    "fail fast by itself when the server closes the connection" in {
      val port = tcpServer(_.close())
      val result = Try(Await.result(HealthRoutes.postgresPing(pingProperties(port))(), 10.seconds))
      result.isFailure shouldBe true
      result.failed.get should not be a[TimeoutException]
      // ended by the closed connection (end of stream or reset, depending on when the close arrives), not by one of the
      // driver's timeouts (the login timeout has no I/O cause, the socket timeout is a SocketTimeoutException)
      val io = causes(result.failed.get).collect { case t: java.io.IOException => t }
      io should not be empty
      io.collect { case t: SocketTimeoutException => t } shouldBe empty

      val (response, body) = call(new HealthRoutes(HealthRoutes.postgresPing(pingProperties(port))).route, "/readyz")
      response.status shouldBe StatusCodes.ServiceUnavailable
      body shouldBe "unavailable"
    }

    "report ready when Postgres refuses the ping with 53300 too_many_connections" in {
      val port = tcpServer(tooManyConnections)
      val ping = HealthRoutes.postgresPing(pingProperties(port))
      val refused = Try(Await.result(ping(), 10.seconds)).failed.get
      refused shouldBe a[java.sql.SQLException]
      refused.asInstanceOf[java.sql.SQLException].getSQLState shouldBe "53300"

      val (response, body) = call(new HealthRoutes(ping).route, "/readyz")
      response.status shouldBe StatusCodes.OK
      body shouldBe "ok"
    }

    "fail at once while the previous ping still runs, instead of queueing behind it" in {
      val accepted = new LinkedBlockingQueue[Socket]()
      val port = tcpServer(accepted.put) // accepts and stays silent until the test closes the connection
      def hangUp(): Unit = Option(accepted.poll(10, TimeUnit.SECONDS)).getOrElse(fail("the ping did not connect")).close()
      val ping = HealthRoutes.postgresPing(pingProperties(port))
      val first = ping()
      val second = ping()
      second.isCompleted shouldBe true // failed at once, not queued
      second.value.get.failed.get shouldBe a[HealthRoutes.PingStillRunning]
      hangUp() // ends the first ping by the closed connection instead of the driver's timeouts
      Try(Await.result(first, 10.seconds)).isFailure shouldBe true
      val third = ping()
      third.isCompleted shouldBe false // the guard is released after the first ping ends
      hangUp()
      Try(Await.result(third, 10.seconds)).isFailure shouldBe true
    }

    "skip a connection property the driver does not know instead of failing" in {
      val port = tcpServer(tooManyConnections)
      val ping = HealthRoutes.postgresPing(pingProperties(port).withFallback(ConfigFactory.parseString("noSuchDriverKey = 1")))
      val failure = Try(Await.result(ping(), 10.seconds)).failed.get
      failure.asInstanceOf[java.sql.SQLException].getSQLState shouldBe "53300" // the ping still reached the server
    }

    "pass further driver properties on to the connection" in {
      // the fake server declines SSL: with sslmode=require the driver gives up before it sees the 53300 answer
      val port = tcpServer(tooManyConnections)
      val ping = HealthRoutes.postgresPing(pingProperties(port).withFallback(ConfigFactory.parseString("sslmode = require")))
      val failure = Try(Await.result(ping(), 10.seconds)).failed.get
      failure shouldBe a[java.sql.SQLException]
      failure.asInstanceOf[java.sql.SQLException].getSQLState should not be "53300"
    }

    "give up by its own driver timeouts when the server never answers" in {
      val port = tcpServer(_ => ()) // accepts and stays silent
      val (result, millis) = elapsedMillis(Await.result(HealthRoutes.postgresPing(pingProperties(port))(), 15.seconds))
      result.isFailure shouldBe true
      result.failed.get should not be a[TimeoutException] // not the Await above
      millis should be < 5000L
    }
  }

  "the protected routes next to the health routes" should {
    // an authenticator that accepts nobody; the dao and the actor are never reached
    val authenticator = (_: Any) => Future.successful(Option.empty[AuthenticatedUser])
    lazy val combined = {
      val node = testKit.createTestProbe[RegisterService.Command]().ref
      new HealthRoutes(() => Future.successful(1)).route ~
        new RegistrationRoutes(authenticator, node).route ~
        new EegRoutes(null, authenticator).route
    }

    "still answer 401 to a GET without a token" in {
      call(combined, "/vfeeg/eeg")._1.status shouldBe StatusCodes.Unauthorized
    }

    "still answer 401 to a POST without a token" in {
      call(combined, "/eeg/register", HttpMethods.POST)._1.status shouldBe StatusCodes.Unauthorized
    }

    "still answer 404 to a POST on an unknown path" in {
      call(combined, "/unknown", HttpMethods.POST)._1.status shouldBe StatusCodes.NotFound
    }
  }
}
