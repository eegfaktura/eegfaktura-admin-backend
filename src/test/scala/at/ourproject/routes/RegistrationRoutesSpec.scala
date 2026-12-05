package at.ourproject.routes

import at.ourproject.services.RegisterService
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorSystem, Behavior}
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.headers.OAuth2BearerToken
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpMethods, HttpRequest, StatusCode, StatusCodes, headers}
import org.apache.pekko.http.scaladsl.server.directives.Credentials
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext, Future}

class RegistrationRoutesSpec extends AnyWordSpecLike with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit("RegistrationRoutesSpec", ConfigFactory.load())
  private implicit val system: ActorSystem[Nothing] = testKit.system
  private implicit val ec: ExecutionContext = system.executionContext

  private val refusal = RegisterService.EegRegisterError(409, RegisterService.eegAlreadyRegistered("te100002", "te100002"))

  // the service's answers; a registration is refused as existing unless a test says otherwise
  @volatile private var registerReply: RegisterService.Command = refusal
  @volatile private var pontonReply: RegisterService.Command = RegisterService.PontonRegisterResponse(200, "registered")

  private val refusingNode: Behavior[RegisterService.Command] = Behaviors.receiveMessage {
    case RegisterService.RegisterEeg(_, _, replyTo) =>
      replyTo ! registerReply
      Behaviors.same
    case RegisterService.PontonRegister(_, _, _, replyTo) =>
      replyTo ! pontonReply
      Behaviors.same
    case _ => Behaviors.same
  }

  private val superuser: Credentials => Future[Option[AuthenticatedUser]] = {
    case _: Credentials.Provided =>
      Future.successful(Some(AuthenticatedUser("sub", None, Map("realm_access" ->
        java.util.Map.of("roles", java.util.List.of(RoleDirectives.SuperuserRole))))))
    case _ => Future.successful(None)
  }

  private val binding = Await.result(Http().newServerAt("127.0.0.1", 0)
    .bind(new RegistrationRoutes(superuser, testKit.spawn(refusingNode)).route), 10.seconds)
  private val port = binding.localAddress.getPort

  // the real actor: it refuses a static allocation before it calls the backend or Keycloak
  private val serviceBinding = Await.result(Http().newServerAt("127.0.0.1", 0)
    .bind(new RegistrationRoutes(superuser, testKit.spawn(RegisterService(null))).route), 10.seconds)
  private val servicePort = serviceBinding.localAddress.getPort

  override def afterAll(): Unit = {
    Await.result(binding.unbind(), 10.seconds)
    Await.result(serviceBinding.unbind(), 10.seconds)
    testKit.shutdownTestKit()
  }

  private val eeg =
    """{"tenant":"te100002","rcNumber":"te100002","communityId":"UNITTEST","name":"UNIT TEST","description":"","online":false,
      |"accountInfo":{"iban":"AT","owner":"Tester","sepa":false},
      |"businessInfo":{"legal":"verein","settlementInterval":"MONTHLY"},
      |"grid":{"id":"AT03001","name":"NETZ","area":"LOCAL","allocation":"DYNAMIC"},
      |"contact":{"street":"Allee","streetNumber":"1a","city":"Stadt","zip":"3456"},
      |"pontonInfo":{"username":"u","password":"p","domain":"d","pontonCommType":"NONE"},
      |"user":{"username":"t","password":"","firstname":"T","lastname":"K","email":"t@test.local"}}""".stripMargin

  "POST /eeg/register" should {
    "answer 409 with code and message for a tenant that exists (261015-ca1)" in {
      val response = Await.result(Http().singleRequest(HttpRequest(HttpMethods.POST, s"http://127.0.0.1:$port/eeg/register",
        List(headers.Authorization(OAuth2BearerToken("token"))), HttpEntity(ContentTypes.`application/json`, eeg))), 10.seconds)

      response.status shouldBe StatusCodes.Conflict
      val body = Await.result(response.entity.toStrict(5.seconds), 10.seconds).data.utf8String
      body should include(""""code":409""")
      body should include(refusal.message)
    }

    "answer 400 with a clear message for a new EEG with static allocation (E6, platform#229)" in {
      val static = eeg.replace("\"allocation\":\"DYNAMIC\"", "\"allocation\":\"STATIC\"")
      static should not be eeg
      val response = Await.result(Http().singleRequest(HttpRequest(HttpMethods.POST, s"http://127.0.0.1:$servicePort/eeg/register",
        List(headers.Authorization(OAuth2BearerToken("token"))), HttpEntity(ContentTypes.`application/json`, static))), 10.seconds)

      response.status shouldBe StatusCodes.BadRequest
      val body = Await.result(response.entity.toStrict(5.seconds), 10.seconds).data.utf8String
      body should include(""""code":400""")
      body should include(RegisterService.StaticAllocationRefused)
    }
  }

  private def postAt(uri: String, body: String): (StatusCode, String) = {
    val response = Await.result(Http().singleRequest(HttpRequest(HttpMethods.POST, s"http://127.0.0.1:$port$uri",
      List(headers.Authorization(OAuth2BearerToken("token"))), HttpEntity(ContentTypes.`application/json`, body))), 10.seconds)
    (response.status, Await.result(response.entity.toStrict(5.seconds), 10.seconds).data.utf8String)
  }

  "POST /eeg/register with the service's answer" should {
    "answer 201 with code, message and the accounts for a registered EEG" in {
      registerReply = RegisterService.EegRegistered(201, "", List(RegisterService.AccountResult("t@test.local", "created", "")))
      try {
        val (status, body) = postAt("/eeg/register", eeg)
        status shouldBe StatusCodes.Created
        body should include(""""code":201""")
        body should include(""""status":"created"""")
      } finally registerReply = refusal
    }

    "answer 502 with code and message when the backend refused or could not be called" in {
      registerReply = RegisterService.EegRegisterError(502, "Creating Tenant failed!")
      try {
        val (status, body) = postAt("/eeg/register", eeg)
        status shouldBe StatusCodes.BadGateway
        body should include(""""code":502""")
      } finally registerReply = refusal
    }
  }

  "POST /eeg/ponton" should {
    val ponton = """{"tenant":"te100002","rcNumber":"te100002","pontonInfo":{"username":"u","password":"p","domain":"d","pontonCommType":"KEP"}}"""

    "answer 200 with status and message when the connection is registered" in {
      val (status, body) = postAt("/eeg/ponton", ponton)
      status shouldBe StatusCodes.OK
      body should include(""""status":200""")
    }

    "answer with the status of the refusal, which the body still carries" in {
      Seq(400 -> StatusCodes.BadRequest, 502 -> StatusCodes.BadGateway).foreach { case (code, expected) =>
        pontonReply = RegisterService.PontonRegisterResponse(code, "refused")
        try {
          val (status, body) = postAt("/eeg/ponton", ponton)
          status shouldBe expected
          body should include(s""""status":$code""")
          body should include(""""message":"refused"""")
        } finally pontonReply = RegisterService.PontonRegisterResponse(200, "registered")
      }
    }
  }

  "GET /eeg/addTenant" should {
    "no longer exist" in {
      val response = Await.result(Http().singleRequest(HttpRequest(HttpMethods.GET,
        s"http://127.0.0.1:$port/eeg/addTenant?tenant=TE100002&email=t%40test.local",
        List(headers.Authorization(OAuth2BearerToken("token"))))), 10.seconds)
      response.discardEntityBytes()
      response.status shouldBe StatusCodes.NotFound
    }
  }
}
