package at.ourproject.routes

import at.ourproject.services.RegisterService
import at.ourproject.testsupport.RouteCalls
import at.ourproject.testsupport.RouteCalls.{call, get, json, post}
import com.typesafe.config.ConfigFactory
import io.circe.Json
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorSystem, Behavior}
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import scala.concurrent.ExecutionContext

class RegistrationRoutesSpec extends AnyWordSpecLike with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit("RegistrationRoutesSpec", ConfigFactory.load())
  private implicit val system: ActorSystem[Nothing] = testKit.system
  private implicit val ec: ExecutionContext = system.executionContext

  private val refusal = RegisterService.EegRegisterError(409, RegisterService.eegAlreadyRegistered("te100002", "te100002"))

  private val registered = RegisterService.PontonRegisterResponse(200, "registered")

  // a node that gives the same answers to every message: no state shared between the tests
  private def answeringNode(register: RegisterService.Command, ponton: RegisterService.Command): Behavior[RegisterService.Command] =
    Behaviors.receiveMessage {
      case RegisterService.RegisterEeg(_, replyTo) =>
        replyTo ! register
        Behaviors.same
      case RegisterService.PontonRegister(_, _, _, replyTo) =>
        replyTo ! ponton
        Behaviors.same
      case _ => Behaviors.same
    }

  // a registration is refused as existing unless a test says otherwise
  private def routesAnswering(register: RegisterService.Command = refusal, ponton: RegisterService.Command = registered) =
    new RegistrationRoutes(RouteCalls.superuser, testKit.spawn(answeringNode(register, ponton))).route

  private val routes = routesAnswering()

  // the real actor: it refuses a static allocation before it calls the backend or Keycloak
  private val serviceRoutes = new RegistrationRoutes(RouteCalls.superuser, testKit.spawn(RegisterService(null))).route

  override def afterAll(): Unit = testKit.shutdownTestKit()

  private val eeg =
    """{"tenant":"te100002","rcNumber":"te100002","communityId":"UNITTEST","name":"UNIT TEST","description":"","online":false,
      |"accountInfo":{"iban":"AT","owner":"Tester","sepa":false},
      |"businessInfo":{"legal":"verein","settlementInterval":"MONTHLY"},
      |"grid":{"id":"AT03001","name":"NETZ","area":"LOCAL","allocation":"DYNAMIC"},
      |"contact":{"street":"Allee","streetNumber":"1a","city":"Stadt","zip":"3456"},
      |"pontonInfo":{"username":"u","password":"p","domain":"d","pontonCommType":"NONE"},
      |"user":{"username":"t","password":"","firstname":"T","lastname":"K","email":"t@test.local"}}""".stripMargin

  private def field[T: io.circe.Decoder](body: String, name: String): Either[io.circe.DecodingFailure, T] =
    json(body).hcursor.get[T](name)

  "POST /eeg/register" should {
    "answer 409 with code and message for a tenant that exists (261015-ca1)" in {
      val (status, body) = call(routes, post("/eeg/register", eeg))
      status shouldBe StatusCodes.Conflict
      field[Int](body, "code") shouldBe Right(409)
      field[String](body, "message") shouldBe Right(refusal.message)
    }

    "answer 400 with a clear message for a new EEG with static allocation (E6, platform#229)" in {
      val static = eeg.replace("\"allocation\":\"DYNAMIC\"", "\"allocation\":\"STATIC\"")
      static should not be eeg
      val (status, body) = call(serviceRoutes, post("/eeg/register", static))
      status shouldBe StatusCodes.BadRequest
      field[Int](body, "code") shouldBe Right(400)
      field[String](body, "message") shouldBe Right(RegisterService.StaticAllocationRefused)
    }

    "answer 201 with code, message and the accounts for a registered EEG" in {
      val created = routesAnswering(register =
        RegisterService.EegRegistered(201, "", List(RegisterService.AccountResult("t@test.local", "created", ""))))
      val (status, body) = call(created, post("/eeg/register", eeg))
      status shouldBe StatusCodes.Created
      field[Int](body, "code") shouldBe Right(201)
      field[List[Json]](body, "accounts").map(_.map(_.hcursor.get[String]("status"))) shouldBe Right(List(Right("created")))
    }

    "answer 502 with code and message when the backend refused or could not be called" in {
      val failed = routesAnswering(register = RegisterService.EegRegisterError(502, "Creating Tenant failed!"))
      val (status, body) = call(failed, post("/eeg/register", eeg))
      status shouldBe StatusCodes.BadGateway
      field[Int](body, "code") shouldBe Right(502)
      field[String](body, "message") shouldBe Right("Creating Tenant failed!")
    }
  }

  "POST /eeg/ponton" should {
    val ponton = """{"tenant":"te100002","rcNumber":"te100002","pontonInfo":{"username":"u","password":"p","domain":"d","pontonCommType":"KEP"}}"""

    "answer 200 with status and message when the connection is registered" in {
      val (status, body) = call(routes, post("/eeg/ponton", ponton))
      status shouldBe StatusCodes.OK
      field[Int](body, "status") shouldBe Right(200)
    }

    "answer with the status of the refusal, which the body still carries" in {
      Seq(400 -> StatusCodes.BadRequest, 502 -> StatusCodes.BadGateway).foreach { case (code, expected) =>
        val refused = routesAnswering(ponton = RegisterService.PontonRegisterResponse(code, "refused"))
        val (status, body) = call(refused, post("/eeg/ponton", ponton))
        status shouldBe expected
        field[Int](body, "status") shouldBe Right(code)
        field[String](body, "message") shouldBe Right("refused")
      }
    }
  }

  "POST /eeg/passwordMail" should {
    "answer with the status and message of the service" in {
      Seq(200 -> StatusCodes.OK, 409 -> StatusCodes.Conflict, 502 -> StatusCodes.BadGateway).foreach { case (code, expected) =>
        val node = testKit.spawn(Behaviors.receiveMessage[RegisterService.Command] {
          case RegisterService.ResendPasswordMail("TE100002", "ottan", replyTo) =>
            replyTo ! RegisterService.PasswordMailResponse(code, "text")
            Behaviors.same
          case _ => Behaviors.same
        })
        val (status, body) = call(new RegistrationRoutes(RouteCalls.superuser, node).route,
          post("/eeg/passwordMail?tenant=TE100002", """{"username":"ottan"}"""))
        status shouldBe expected
        field[Int](body, "code") shouldBe Right(code)
        field[String](body, "message") shouldBe Right("text")
      }
    }

    "refuse a caller without a token" in {
      val request = post("/eeg/passwordMail?tenant=TE100002", """{"username":"ottan"}""")
      call(routes, request.withHeaders(Nil))._1 shouldBe StatusCodes.Unauthorized
    }

    "refuse a caller who is no superuser" in {
      val noSuperuser = new RegistrationRoutes(
        _ => scala.concurrent.Future.successful(Some(AuthenticatedUser("sub", None, None, Set.empty))), testKit.spawn(answeringNode(refusal, registered))).route
      call(noSuperuser, post("/eeg/passwordMail?tenant=TE100002", """{"username":"ottan"}"""))._1 shouldBe StatusCodes.Forbidden
    }
  }

  "GET /eeg/addTenant" should {
    "no longer exist" in {
      call(routes, get("/eeg/addTenant?tenant=TE100002&email=t%40test.local"))._1 shouldBe StatusCodes.NotFound
    }
  }
}
