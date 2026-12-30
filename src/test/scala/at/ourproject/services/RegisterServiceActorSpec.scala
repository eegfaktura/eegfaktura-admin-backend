package at.ourproject.services

import at.energydash.admin.{RegisterPontonRequest, RegisterPontonService, RegisterPontonServiceHandler, RegisteredPontonReply}
import at.ourproject.admin.{AdminEegService, AdminEegServiceHandler, UpdateEegReply, UpdateEegRequest}
import at.ourproject.keycloak.{AccountStatus, KeycloakAccounts, KeycloakClient}
import at.ourproject.logging.LogContext
import at.ourproject.register.{EegRequest, EegResponse, RegisterEegRequest, RegisterEegService, RegisterEegServiceHandler, RegisteredEegReply}
import at.ourproject.dao.SettlementIntervalType
import at.ourproject.services.RegisterService._
import com.typesafe.config.ConfigFactory
import at.ourproject.testsupport.{LogCapture, UnexpectedAccounts}
import org.apache.pekko.actor.testkit.typed.scaladsl.{ActorTestKit, LoggingTestKit, TestProbe}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.grpc.scaladsl.ServiceHandler
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{HttpRequest, HttpResponse}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Future}

class RegisterServiceActorSpec extends AnyWordSpecLike with Matchers with BeforeAndAfterAll {

  // The gRPC stubs run in their own actor system on port 0; the system under
  // test is created afterwards with the bound ports as client config.
  private val stubKit = ActorTestKit("grpc-stubs",
    ConfigFactory.parseString("pekko.http.server.preview.enable-http2 = on").withFallback(ConfigFactory.load()))
  private implicit val stubSystem: ActorSystem[Nothing] = stubKit.system

  private object PontonStub extends RegisterPontonService {
    val registered = new ConcurrentLinkedQueue[RegisterPontonRequest]()
    override def register(in: RegisterPontonRequest): Future[RegisteredPontonReply] = {
      registered.add(in)
      Future.successful(RegisteredPontonReply(status = 200, message = "registered"))
    }
    override def update(in: RegisterPontonRequest): Future[RegisteredPontonReply] =
      Future.successful(RegisteredPontonReply(status = 200))
  }

  private object AdminStub extends AdminEegService {
    @volatile var reply: () => Future[UpdateEegReply] = () => Future.successful(UpdateEegReply(status = 201))
    override def updateValue(in: UpdateEegRequest): Future[UpdateEegReply] = reply()
  }

  private object EegStub extends RegisterEegService {
    val registered = new ConcurrentLinkedQueue[RegisterEegRequest]()
    @volatile var status: Int = 201
    override def register(in: RegisterEegRequest): Future[RegisteredEegReply] = {
      registered.add(in)
      Future.successful(RegisteredEegReply(status = status))
    }
    override def eegExists(in: EegRequest): Future[EegResponse] = Future.successful(EegResponse(exists = false))
  }

  private def bindPort(handler: HttpRequest => Future[HttpResponse]): Int =
    Await.result(Http().newServerAt("127.0.0.1", 0).bind(handler), 10.seconds).localAddress.getPort

  // admin and EEG client share the "register.RegisterEegService" client settings
  private val eegPort = bindPort(ServiceHandler.concatOrNotFound(
    AdminEegServiceHandler.partial(AdminStub), RegisterEegServiceHandler.partial(EegStub)))
  private val pontonPort = bindPort(RegisterPontonServiceHandler(PontonStub))

  private val testKit = ActorTestKit(ConfigFactory.parseString(
    s"""
       |pekko.grpc.client."register.RegisterEegService".host = "127.0.0.1"
       |pekko.grpc.client."register.RegisterEegService".port = $eegPort
       |pekko.grpc.client."register.RegisterPontonService".host = "127.0.0.1"
       |pekko.grpc.client."register.RegisterPontonService".port = $pontonPort
       |""".stripMargin).withFallback(ConfigFactory.load()))

  override def afterAll(): Unit = {
    testKit.shutdownTestKit()
    stubKit.shutdownTestKit()
  }

  private val RequestFields = Map("request.id" -> "req-1", "tenant.id" -> "TE100002")

  private def pontonRegister(probe: TestProbe[Command]): PontonRegister =
    PontonRegister("TE100002", "te100002",
      PontonInfo("te100002", "secret", "eda.test", PontonCommType.KEP), probe.ref)

  "PontonRegister" should {
    "reply with the success status when registration and update succeed (update 201)" in {
      AdminStub.reply = () => Future.successful(UpdateEegReply(status = 201))
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()

      service ! pontonRegister(probe)

      probe.expectMessage(10.seconds, PontonRegisterResponse(200, "registered"))
    }

    "reply with the success status when the update answers 200" in {
      AdminStub.reply = () => Future.successful(UpdateEegReply(status = 200))
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()

      service ! pontonRegister(probe)

      probe.expectMessage(10.seconds, PontonRegisterResponse(200, "registered"))
    }

    "reply 502 with the backend's message when the EEG update reports a failure" in {
      AdminStub.reply = () => Future.successful(UpdateEegReply(status = 404, message = "update failed"))
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()

      service ! pontonRegister(probe)

      probe.expectMessage(10.seconds, PontonRegisterResponse(502, "update failed"))
    }

    "reply 502 when the EEG update call fails" in {
      AdminStub.reply = () => Future.failed(new RuntimeException("backend down"))
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()

      service ! pontonRegister(probe)

      probe.expectMessageType[PontonRegisterResponse](10.seconds).status shouldBe 502
    }
  }

  private def eeg(online: Boolean, commType: PontonCommType.Value): Eeg =
    Eeg("te100002", "te100002", "UNITTEST", "UNIT TEST REGISTRATION", "", online,
      AccountInfo(iban = "ATIBAN000111", owner = "Tester", sepa = false),
      BusinessInfo(legal = EegLegalType.verein, settlementInterval = SettlementIntervalType.MONTHLY),
      Grid(id = "AT03001", name = "NETZ GR", area = GridAreaType.LOCAL, allocation = GridAllocationType.DYNAMIC),
      Contact(street = "Allee", streetNumber = "1a", city = "Solarvilage", zip = "3456", web = None, phone = None),
      PontonInfo(username = "te100002", password = "secret", domain = "eda.test", pontonCommType = commType),
      UserInfo(username = "tester", password = "", firstname = "Tester", lastname = "Korrekt", email = "tester@test.local"))

  /**
   * Keycloak without Keycloak: a login of `existing` is linked, any other created; `failing` e-mails fail with `failure`,
   * `refusing` e-mails get the refusal of an account with less rights, the accounts of `brokenTenants` cannot be listed.
   * Records the new accounts (login, tenant) and the linked tenants.
   */
  private class FakeAccounts(existing: Set[String] = Set.empty, failing: String => Boolean = _ => false,
                             refusing: String => Boolean = _ => false, brokenTenants: Set[String] = Set.empty,
                             failure: => Throwable = new RuntimeException("keycloak down")) extends UnexpectedAccounts {
    val created = new ConcurrentLinkedQueue[(KeycloakClient.User, String)]()
    val linked = new ConcurrentLinkedQueue[String]()
    override def getGroups: List[org.keycloak.representations.idm.GroupRepresentation] = Nil
    override def ensureAccount(tenant: String, user: KeycloakClient.User,
                               userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): KeycloakClient.EnsuredAccount =
      if (failing(user.email)) throw failure
      else if (refusing(user.email)) throw new KeycloakClient.AccountRefused(KeycloakClient.LessRights)
      else if (existing.contains(user.email)) { linked.add(tenant); KeycloakClient.EnsuredAccount(AccountStatus.linked, "id-1", locked = user.email.startsWith("locked")) }
      else { created.add(user -> tenant); KeycloakClient.EnsuredAccount(AccountStatus.created, "id-1", mailFailed = user.email.startsWith("nomail")) }
    override def listAccounts(tenant: String): List[KeycloakClient.AccountView] =
      if (brokenTenants.contains(tenant)) throw new RuntimeException("keycloak down")
      else List(KeycloakClient.AccountView("ottan", "Anna", "Ott", "anna@test.local", enabled = true, passwordPending = true))
  }

  /** No account has the e-mail yet. */
  private def newUserKeycloak: FakeAccounts = new FakeAccounts()

  // the reply to a registration without a list: the contact got a new login
  private val contactCreated = EegRegistered(201, "", List(AccountResult("tester@test.local", "created", "")))

  /** Every lookup of an account fails, as when Keycloak is down. */
  private def failingKeycloak: KeycloakAccounts =
    new FakeAccounts(failing = _ => true, failure = new IllegalStateException("keycloak down"))

  "RegisterEeg" should {
    "register an online EEG at Ponton with type KEP" in {
      PontonStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = true, PontonCommType.KEP), "support-1", probe.ref)

      probe.expectMessage(10.seconds, contactCreated)
      PontonStub.registered.size shouldBe 1
      PontonStub.registered.peek().pontonCommType shouldBe "KEP"
    }

    "reject an online EEG with MAIL transport before registering anything" in {
      PontonStub.registered.clear()
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = true, PontonCommType.MAIL), "support-1", probe.ref)

      probe.expectMessage(10.seconds, EegRegisterError(400, MailNotSupported))
      EegStub.registered.size shouldBe 0
      PontonStub.registered.size shouldBe 0
    }

    "reject a new EEG with static allocation before registering anything (E6, platform#229)" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()
      val static = eeg(online = false, PontonCommType.NONE)

      service ! RegisterEeg(static.copy(grid = static.grid.copy(allocation = GridAllocationType.STATIC)), "support-1", probe.ref)

      probe.expectMessage(10.seconds, EegRegisterError(400, StaticAllocationRefused))
      EegStub.registered.size shouldBe 0
    }

    "pass the community types P2P and EVA to the backend as their gRPC values" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()
      val base = eeg(online = false, PontonCommType.NONE)

      service ! RegisterEeg(base.copy(grid = base.grid.copy(area = GridAreaType.P2P)), "support-1", probe.ref)
      probe.expectMessage(10.seconds, contactCreated)
      service ! RegisterEeg(base.copy(grid = base.grid.copy(area = GridAreaType.EVA)), "support-1", probe.ref)
      probe.expectMessage(10.seconds, contactCreated)

      EegStub.registered.toArray(Array.empty[RegisterEegRequest]).map(_.area).toList shouldBe
        List(RegisterEegRequest.GRID_AREA.P2P, RegisterEegRequest.GRID_AREA.EVA)
    }

    "pass the legal form keine to the backend as its gRPC value (platform#287)" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()
      val base = eeg(online = false, PontonCommType.NONE)

      service ! RegisterEeg(base.copy(businessInfo = base.businessInfo.copy(legal = EegLegalType.keine)), "support-1", probe.ref)
      probe.expectMessage(10.seconds, contactCreated)

      EegStub.registered.toArray(Array.empty[RegisterEegRequest]).map(_.legal).toList shouldBe
        List(RegisterEegRequest.EEG_LEGAL.keine)
    }

    // that no second account is created on such an error is pinned in KeycloakClientSpec ("pass a Keycloak error on
    // instead of creating a second account"); this fake fails before anything is created
    "report the contact's login as failed when Keycloak cannot tell whether the user exists" in {
      val service = testKit.spawn(RegisterService(new FakeAccounts(failing = _ => true)))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = false, PontonCommType.NONE), "support-1", probe.ref)

      probe.expectMessage(10.seconds, EegRegistered(201, "", List(AccountResult("tester@test.local", "failed", "keycloak down"))))
    }

    "set up the contact's login with the registered tenant" in {
      val kc = newUserKeycloak
      val service = testKit.spawn(RegisterService(kc))
      val probe = testKit.createTestProbe[Command]()
      val gea = eeg(online = false, PontonCommType.NONE).copy(tenant = " GC123456-001 ", rcNumber = "GC123456",
        user = UserInfo(username = "kontakt", password = "start123", firstname = "Tester", lastname = "Korrekt", email = "tester@test.local"))

      service ! RegisterEeg(gea, "support-1", probe.ref)

      probe.expectMessage(10.seconds, contactCreated)
      kc.created.toArray.toList shouldBe List(
        KeycloakClient.User(Some("kontakt"), "Tester", "Korrekt", "tester@test.local", Some("start123")) -> "GC123456-001")
    }

    "link an existing account of the contact with the community's tenant" in {
      val kc = new FakeAccounts(existing = Set("tester@test.local"))
      val service = testKit.spawn(RegisterService(kc))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = false, PontonCommType.NONE).copy(tenant = "GC123456-001", rcNumber = "GC123456"), "support-1", probe.ref)

      probe.expectMessage(10.seconds, EegRegistered(201, "", List(AccountResult("tester@test.local", "linked", ""))))
      kc.linked.toArray.toList shouldBe List("GC123456-001")
    }

    "refuse an invalid tenant without a list too, before the community is registered" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = false, PontonCommType.NONE).copy(tenant = "TE 100002"), "support-1", probe.ref)

      probe.expectMessage(10.seconds, EegRegisterError(400, "Tenant ungültig"))
      EegStub.registered.size shouldBe 0
    }

    "not register at Ponton for type NONE" in {
      PontonStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = true, PontonCommType.NONE), "support-1", probe.ref)

      probe.expectMessage(10.seconds, contactCreated)
      PontonStub.registered.size shouldBe 0
    }
  }

  "RegisterEeg with a list of accounts" should {
    "set up exactly the listed accounts and report the result per account" in {
      val kc = new FakeAccounts(existing = Set("linked@test.local"), failing = Set("fails@test.local"))
      val service = testKit.spawn(RegisterService(kc))
      val probe = testKit.createTestProbe[Command]()
      val withAccounts = eeg(online = false, PontonCommType.NONE).copy(accounts = Some(List(
        AccountUser("Neu", "Account", "new@test.local"),
        AccountUser("Alt", "Account", "linked@test.local"),
        AccountUser("Kaputt", "Account", "fails@test.local"),
        AccountUser("Ohne", "Mail", "keine-mail"),
        AccountUser("Neu", "Account", "NEW@test.local"))))

      service ! RegisterEeg(withAccounts, "support-1", probe.ref)

      val reply = probe.expectMessageType[EegRegistered](10.seconds)
      reply.code shouldBe 201
      reply.accounts.map(r => (r.email, r.status)) shouldBe List(
        ("new@test.local", "created"), ("linked@test.local", "linked"), ("fails@test.local", "failed"), ("keine-mail", "failed"))
      kc.created.size shouldBe 1
    }
  }

  "RegisterEeg of a tenant the backend already knows" should {
    // every Keycloak call fails the test: the new admin must not get the community (261015-ca1)
    def untouchedKeycloak: KeycloakAccounts = new UnexpectedAccounts

    def refused(registration: Eeg) = {
      PontonStub.registered.clear()
      EegStub.status = EegExistsStatus
      try {
        val service = testKit.spawn(RegisterService(untouchedKeycloak))
        val probe = testKit.createTestProbe[Command]()

        service ! RegisterEeg(registration, "support-1", probe.ref)

        probe.expectMessage(10.seconds, EegRegisterError(409, eegAlreadyRegistered("te100002", "te100002")))
        PontonStub.registered.size shouldBe 0
      } finally EegStub.status = 201
    }

    "be refused without a Ponton or Keycloak step" in {
      refused(eeg(online = true, PontonCommType.KEP))
    }

    "hand the backend the tenant without spaces" in {
      EegStub.registered.clear()
      refused(eeg(online = false, PontonCommType.NONE).copy(tenant = " te100002 ",
        accounts = Some(List(AccountUser("Neu", "Account", "new@test.local")))))
      EegStub.registered.peek().tenant shouldBe "te100002"
    }

    "be refused with a list of accounts as well" in {
      refused(eeg(online = true, PontonCommType.KEP).copy(accounts = Some(List(AccountUser("Neu", "Account", "new@test.local")))))
    }
  }

  "RegisterEeg when the backend fails" should {
    "not call Ponton" in {
      PontonStub.registered.clear()
      EegStub.status = 500
      try {
        val service = testKit.spawn(RegisterService(newUserKeycloak))
        val probe = testKit.createTestProbe[Command]()

        service ! RegisterEeg(eeg(online = true, PontonCommType.KEP), "support-1", probe.ref)

        probe.expectMessage(10.seconds, EegRegisterError(502, "Creating Tenant failed!"))
        PontonStub.registered.size shouldBe 0
      } finally EegStub.status = 201
    }

    // backend#147 answers a community type it does not know with reply status 400
    "answer with an error when the backend refuses the registration with 400" in {
      PontonStub.registered.clear()
      EegStub.status = 400
      try {
        val service = testKit.spawn(RegisterService(newUserKeycloak))
        val probe = testKit.createTestProbe[Command]()

        service ! RegisterEeg(eeg(online = true, PontonCommType.KEP), "support-1", probe.ref)

        probe.expectMessage(10.seconds, EegRegisterError(502, "Creating Tenant failed!"))
        PontonStub.registered.size shouldBe 0
      } finally EegStub.status = 201
    }
  }

  "RegisterEeg with a list and an invalid tenant" should {
    "be refused before the community is registered" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(new FakeAccounts()))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = false, PontonCommType.NONE).copy(tenant = "TE 100002",
        accounts = Some(List(AccountUser("Neu", "Account", "new@test.local")))), "support-1", probe.ref)

      probe.expectMessage(10.seconds, EegRegisterError(400, "Tenant ungültig"))
      EegStub.registered.size shouldBe 0
    }
  }

  "AddAccount" should {
    "reply 200 with the result" in {
      val service = testKit.spawn(RegisterService(new FakeAccounts(existing = Set("linked@test.local", "locked@test.local"))))
      val probe = testKit.createTestProbe[Command]()

      service ! AddAccount("TE100002", AccountUser("Alt", "Account", "linked@test.local"), "support-1", probe.ref)
      probe.expectMessage(10.seconds, AddAccountResponse(200, AccountResult("linked@test.local", "linked", "")))
      service ! AddAccount("TE100002", AccountUser("Alt", "Account", "locked@test.local"), "support-1", probe.ref)
      probe.expectMessage(10.seconds, AddAccountResponse(200, AccountResult("locked@test.local", "linked", KeycloakClient.AccountDisabled)))
    }

    "say that the mail to set the password failed, and log who created which account" in {
      val service = testKit.spawn(RegisterService(new FakeAccounts()))
      val probe = testKit.createTestProbe[Command]()

      LogCapture("at.ourproject.account") { log =>
        service ! AddAccount("TE100002", AccountUser("Neu", "Account", "nomail@test.local"), "support-1", probe.ref)
        probe.expectMessage(10.seconds, AddAccountResponse(200, AccountResult("nomail@test.local", "created", "", mailFailed = true)))
        log.events.map(_.getKeyValuePairs.toArray.map(_.toString).toSet) shouldBe
          List(Set("event.action=\"account.create\"", "event.outcome=\"success\"", "user.id=\"support-1\"", "user.target.id=\"id-1\""))
      }
    }

    "reply 400 for invalid input or a missing tenant, 500 when Keycloak fails" in {
      val service = testKit.spawn(RegisterService(new FakeAccounts(failing = Set("fails@test.local"), refusing = Set("member@test.local"))))
      val probe = testKit.createTestProbe[Command]()

      service ! AddAccount("TE100002", AccountUser("", "Account", "x@test.local"), "support-1", probe.ref)
      probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe 400
      service ! AddAccount(" ", AccountUser("Neu", "Account", "x@test.local"), "support-1", probe.ref)
      probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe 400
      service ! AddAccount("""TE100002","RC999999""", AccountUser("Neu", "Account", "x@test.local"), "support-1", probe.ref)
      probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe 400
      service ! AddAccount("TE100002", AccountUser("Kaputt", "Account", "fails@test.local"), "support-1", probe.ref)
      probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe 500
      service ! AddAccount("TE100002", AccountUser("Mit", "Glied", "member@test.local"), "support-1", probe.ref)
      val refused = probe.expectMessageType[AddAccountResponse](10.seconds)
      refused.status shouldBe 409
      refused.result.message shouldBe KeycloakClient.LessRights
    }
  }

  "AddAccount with a broken classpath (platform#190)" should {
    "answer and keep the actor running" in {
      val service = testKit.spawn(RegisterService(new FakeAccounts(failing = Set("fails@test.local"), failure = new NoClassDefFoundError("org/Missing"))))
      val probe = testKit.createTestProbe[Command]()
      Seq("fails@test.local" -> 500, "neu@test.local" -> 200).foreach { case (email, status) =>
        service ! AddAccount("TE100002", AccountUser("Neu", "Account", email), "support-1", probe.ref)
        probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe status
      }
    }
  }

  "ListAccounts" should {
    "reply with the accounts, or 500 when Keycloak fails" in {
      val service = testKit.spawn(RegisterService(new FakeAccounts(brokenTenants = Set("BROKEN"))))
      val probe = testKit.createTestProbe[Command]()

      service ! ListAccounts("TE100002", probe.ref)
      probe.expectMessageType[ListAccountsResponse](10.seconds).accounts.map(_.email) shouldBe List("anna@test.local")
      service ! ListAccounts("BROKEN", probe.ref)
      probe.expectMessageType[ListAccountsResponse](10.seconds).status shouldBe 500
      service ! ListAccounts("", probe.ref)
      probe.expectMessageType[ListAccountsResponse](10.seconds).status shouldBe 400
    }
  }

  "PontonRegister with MAIL transport" should {
    "be rejected without calling Ponton" in {
      PontonStub.registered.clear()
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()

      service ! PontonRegister("TE100002", "te100002",
        PontonInfo("te100002", "secret", "eda.test", PontonCommType.MAIL), probe.ref)

      probe.expectMessage(10.seconds, PontonRegisterResponse(400, MailNotSupported))
      PontonStub.registered.size shouldBe 0
    }
  }

  "PontonRegister with type NONE" should {
    "be rejected without calling Ponton or the backend" in {
      PontonStub.registered.clear()
      val updated = new java.util.concurrent.atomic.AtomicBoolean(false)
      AdminStub.reply = () => { updated.set(true); Future.successful(UpdateEegReply(status = 201)) }
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()

      service ! PontonRegister("TE100002", "te100002",
        PontonInfo("te100002", "secret", "eda.test", PontonCommType.NONE), probe.ref)

      probe.expectMessage(10.seconds, PontonRegisterResponse(400, NoPontonSelected))
      PontonStub.registered.size shouldBe 0
      updated.get shouldBe false
    }
  }

  "RegisterService" should {
    "keep running after an exception escapes a message" in {
      AdminStub.reply = () => Future.successful(UpdateEegReply(status = 201))
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()
      def ponton(rcNumber: String) =
        PontonRegister("TE100002", rcNumber, PontonInfo("te100002", "secret", "eda.test", PontonCommType.KEP), probe.ref)

      // the RC number is upper-cased in the message handler itself: without one the handler throws
      LoggingTestKit.error[NullPointerException].expect {
        service ! ponton(null)
      }(testKit.system)
      probe.expectNoMessage(500.millis)

      service ! ponton("te100002")
      probe.expectMessage(10.seconds, PontonRegisterResponse(200, "registered"))
    }
  }

  "the error lines" should {
    "carry the exception, but not its text in the message" in {
      val service = testKit.spawn(RegisterService(new FakeAccounts(brokenTenants = Set("BROKEN"))))
      val probe = testKit.createTestProbe[Command]()

      LoggingTestKit.error[RuntimeException]
        .withMessageContains("Listing the accounts of tenant BROKEN")
        .withCustom(event => !event.message.contains("keycloak down"))
        .expect {
          service ! ListAccounts("BROKEN", probe.ref)
        }(testKit.system)
      probe.expectMessageType[ListAccountsResponse](10.seconds).status shouldBe 500
    }

    "carry the exception of a failed Keycloak step of a registration" in {
      val service = testKit.spawn(RegisterService(failingKeycloak))
      val probe = testKit.createTestProbe[Command]()

      LoggingTestKit.error[IllegalStateException]
        .withMessageContains("Setting up an account for tenant TE100002 failed")
        .expect {
          service ! RegisterEeg(eeg(online = false, PontonCommType.NONE), "support-1", probe.ref)
        }(testKit.system)
      probe.expectMessageType[EegRegistered](10.seconds).accounts.map(_.status) shouldBe List("failed")
    }

    "keep the fields of the request the message was created in, in the actor" in {
      val service = testKit.spawn(RegisterService(new FakeAccounts(brokenTenants = Set("BROKEN"))))
      val probe = testKit.createTestProbe[Command]()

      LoggingTestKit.error[RuntimeException].withMdc(RequestFields).expect {
        service ! LogContext.scoped(RequestFields)(ListAccounts("BROKEN", probe.ref))
      }(testKit.system)
    }

    "keep the fields of the request in the callback of a registration" in {
      val service = testKit.spawn(RegisterService(failingKeycloak))
      val probe = testKit.createTestProbe[Command]()

      LoggingTestKit.error[IllegalStateException].withMdc(RequestFields).expect {
        service ! LogContext.scoped(RequestFields)(RegisterEeg(eeg(online = false, PontonCommType.NONE), "support-1", probe.ref))
      }(testKit.system)
    }
  }
}
