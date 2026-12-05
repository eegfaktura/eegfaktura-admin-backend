package at.ourproject.services

import at.energydash.admin.{RegisterPontonRequest, RegisterPontonService, RegisterPontonServiceHandler, RegisteredPontonReply}
import at.ourproject.admin.{AdminEegService, AdminEegServiceHandler, UpdateEegReply, UpdateEegRequest}
import at.ourproject.keycloak.KeycloakClient
import at.ourproject.logging.LogContext
import at.ourproject.register.{EegRequest, EegResponse, RegisterEegRequest, RegisterEegService, RegisterEegServiceHandler, RegisteredEegReply}
import at.ourproject.services.RegisterService._
import com.typesafe.config.ConfigFactory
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
import scala.util.{Success, Try}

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

  private def keycloak(addTenant: () => Unit): KeycloakClient = new KeycloakClient(null, null) {
    override def getUserId(email: String): Try[String] = Success("user-id")
    override def addTenantToUser(userId: String, tenant: String): Unit = addTenant()
  }

  private def pontonRegister(probe: TestProbe[Command]): PontonRegister =
    PontonRegister("TE100002", "te100002",
      PontonInfo("te100002", "secret", "eda.test", None, None, PontonCommType.KEP), probe.ref)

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

    "reply with the update status when the EEG update reports a failure" in {
      AdminStub.reply = () => Future.successful(UpdateEegReply(status = 502, message = "update failed"))
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()

      service ! pontonRegister(probe)

      probe.expectMessage(10.seconds, PontonRegisterResponse(502, "update failed"))
    }

    "reply 500 when the EEG update call fails" in {
      AdminStub.reply = () => Future.failed(new RuntimeException("backend down"))
      val service = testKit.spawn(RegisterService(null))
      val probe = testKit.createTestProbe[Command]()

      service ! pontonRegister(probe)

      probe.expectMessageType[PontonRegisterResponse](10.seconds).status shouldBe 500
    }
  }

  private def eeg(online: Boolean, commType: PontonCommType.Value): Eeg =
    Eeg("te100002", "te100002", "UNITTEST", "UNIT TEST REGISTRATION", "", online,
      AccountInfo(iban = "ATIBAN000111", owner = "Tester", sepa = false),
      BusinessInfo(legal = EegLegalType.verein, settlementInterval = EegSettlementType.MONTHLY),
      Grid(id = "AT03001", name = "NETZ GR", area = GridAreaType.LOCAL, allocation = GridAllocationType.DYNAMIC),
      Contact(street = "Allee", streetNumber = "1a", city = "Solarvilage", zip = "3456", web = None, phone = None),
      PontonInfo(username = "te100002", password = "secret", domain = "eda.test", host = None, port = None, pontonCommType = commType),
      UserInfo(username = "tester", password = "", firstname = "Tester", lastname = "Korrekt", email = "tester@test.local"))

  /** No account has the e-mail yet; records the logins it creates with their tenant. */
  private class NewUserKeycloak extends KeycloakClient(null, null) {
    val created = new ConcurrentLinkedQueue[(KeycloakClient.User, String)]()
    override protected def searchUsersByEmail(email: String): java.util.List[org.keycloak.representations.idm.UserRepresentation] =
      java.util.List.of()
    override def getGroups: List[org.keycloak.representations.idm.GroupRepresentation] = Nil
    override def createUser(user: KeycloakClient.User, tenant: String,
                            userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): Unit = created.add(user -> tenant)
  }
  private def newUserKeycloak: KeycloakClient = new NewUserKeycloak

  // the reply to a registration without a list: the contact got a new login
  private val contactCreated = EegRegistered(201, "", List(AccountResult("tester@test.local", "created", "")))

  /** Every lookup of an account fails, as when Keycloak is down. */
  private def failingKeycloak: KeycloakClient = new KeycloakClient(null, null) {
    override protected def searchUsersByEmail(email: String): java.util.List[org.keycloak.representations.idm.UserRepresentation] =
      throw new IllegalStateException("keycloak down")
    override def getGroups: List[org.keycloak.representations.idm.GroupRepresentation] = Nil
  }

  "RegisterEeg" should {
    "register an online EEG at Ponton with type KEP" in {
      PontonStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = true, PontonCommType.KEP), Nil, probe.ref)

      probe.expectMessage(10.seconds, contactCreated)
      PontonStub.registered.size shouldBe 1
      PontonStub.registered.peek().pontonCommType shouldBe "KEP"
    }

    "reject an online EEG with MAIL transport before registering anything" in {
      PontonStub.registered.clear()
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = true, PontonCommType.MAIL), Nil, probe.ref)

      probe.expectMessage(10.seconds, EegRegisterError(400, MailNotSupported))
      EegStub.registered.size shouldBe 0
      PontonStub.registered.size shouldBe 0
    }

    "reject a new EEG with static allocation before registering anything (E6, platform#229)" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()
      val static = eeg(online = false, PontonCommType.NONE)

      service ! RegisterEeg(static.copy(grid = static.grid.copy(allocation = GridAllocationType.STATIC)), Nil, probe.ref)

      probe.expectMessage(10.seconds, EegRegisterError(400, StaticAllocationRefused))
      EegStub.registered.size shouldBe 0
    }

    "pass the community types P2P and EVA to the backend as their gRPC values" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()
      val base = eeg(online = false, PontonCommType.NONE)

      service ! RegisterEeg(base.copy(grid = base.grid.copy(area = GridAreaType.P2P)), Nil, probe.ref)
      probe.expectMessage(10.seconds, contactCreated)
      service ! RegisterEeg(base.copy(grid = base.grid.copy(area = GridAreaType.EVA)), Nil, probe.ref)
      probe.expectMessage(10.seconds, contactCreated)

      EegStub.registered.toArray(Array.empty[RegisterEegRequest]).map(_.area).toList shouldBe
        List(RegisterEegRequest.GRID_AREA.P2P, RegisterEegRequest.GRID_AREA.EVA)
    }

    "pass the legal form keine to the backend as its gRPC value (platform#287)" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()
      val base = eeg(online = false, PontonCommType.NONE)

      service ! RegisterEeg(base.copy(businessInfo = base.businessInfo.copy(legal = EegLegalType.keine)), Nil, probe.ref)
      probe.expectMessage(10.seconds, contactCreated)

      EegStub.registered.toArray(Array.empty[RegisterEegRequest]).map(_.legal).toList shouldBe
        List(RegisterEegRequest.EEG_LEGAL.keine)
    }

    "report the contact's login as failed and create no user when Keycloak cannot tell whether the user exists" in {
      val created = new java.util.concurrent.atomic.AtomicBoolean(false)
      val kc = new KeycloakClient(null, null) {
        override protected def searchUsersByEmail(email: String): java.util.List[org.keycloak.representations.idm.UserRepresentation] =
          throw new RuntimeException("keycloak down")
        override def getGroups: List[org.keycloak.representations.idm.GroupRepresentation] = Nil
        override def createUser(user: KeycloakClient.User, tenant: String,
                                userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): Unit = created.set(true)
      }
      val service = testKit.spawn(RegisterService(kc))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = false, PontonCommType.NONE), Nil, probe.ref)

      probe.expectMessage(10.seconds, EegRegistered(201, "", List(AccountResult("tester@test.local", "failed", "keycloak down"))))
      created.get shouldBe false
    }

    // 261205-mm1: the contact's login gets the community's tenant, also where it differs from the RC number (GEA)
    "give the contact's login the community's tenant, not the RC number" in {
      val kc = new NewUserKeycloak
      val service = testKit.spawn(RegisterService(kc))
      val probe = testKit.createTestProbe[Command]()
      val gea = eeg(online = false, PontonCommType.NONE).copy(tenant = " GC123456-001 ", rcNumber = "GC123456",
        user = UserInfo(username = "kontakt", password = "start123", firstname = "Tester", lastname = "Korrekt", email = "tester@test.local"))

      service ! RegisterEeg(gea, Nil, probe.ref)

      probe.expectMessage(10.seconds, contactCreated)
      kc.created.toArray.toList shouldBe List(
        KeycloakClient.User(Some("kontakt"), "Tester", "Korrekt", "tester@test.local", Some("start123")) -> "GC123456-001")
    }

    "link an existing account of the contact with the community's tenant" in {
      val configured = new ConcurrentLinkedQueue[String]()
      val kc = new KeycloakClient(null, null) {
        override protected def searchUsersByEmail(email: String): java.util.List[org.keycloak.representations.idm.UserRepresentation] = {
          val u = new org.keycloak.representations.idm.UserRepresentation(); u.setId("user-1"); java.util.List.of(u)
        }
        override def getGroups: List[org.keycloak.representations.idm.GroupRepresentation] = Nil
        override def configureUser(userId: String, tenant: String, userInfo: KeycloakClient.User,
                                   userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): Unit = configured.add(tenant)
      }
      val service = testKit.spawn(RegisterService(kc))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = false, PontonCommType.NONE).copy(tenant = "GC123456-001", rcNumber = "GC123456"), Nil, probe.ref)

      probe.expectMessage(10.seconds, EegRegistered(201, "", List(AccountResult("tester@test.local", "linked", ""))))
      configured.toArray.toList shouldBe List("GC123456-001")
    }

    "refuse an invalid tenant without a list too, before the community is registered" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = false, PontonCommType.NONE).copy(tenant = "TE 100002"), Nil, probe.ref)

      probe.expectMessage(10.seconds, EegRegisterError(400, "Tenant ungültig"))
      EegStub.registered.size shouldBe 0
    }

    "not register at Ponton for type NONE" in {
      PontonStub.registered.clear()
      val service = testKit.spawn(RegisterService(newUserKeycloak))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = true, PontonCommType.NONE), Nil, probe.ref)

      probe.expectMessage(10.seconds, contactCreated)
      PontonStub.registered.size shouldBe 0
    }
  }

  private class AccountKeycloak(existing: Set[String], failing: Set[String] = Set.empty) extends KeycloakClient(null, null) {
    val created = new ConcurrentLinkedQueue[String]()
    override def getGroups: List[org.keycloak.representations.idm.GroupRepresentation] = Nil
    override def createUser(user: KeycloakClient.User, tenant: String,
                            userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): Unit = ()
    override def ensureAccount(tenant: String, user: KeycloakClient.User,
                               userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): at.ourproject.keycloak.AccountStatus.Value =
      if (failing.contains(user.email)) throw new RuntimeException("keycloak down")
      else if (user.email.startsWith("member")) throw new IllegalStateException(KeycloakClient.LessRights)
      else if (existing.contains(user.email)) at.ourproject.keycloak.AccountStatus.linked
      else { created.add(user.email); at.ourproject.keycloak.AccountStatus.created }
    override def listAccounts(tenant: String): List[KeycloakClient.AccountView] =
      if (tenant == "BROKEN") throw new RuntimeException("keycloak down")
      else List(KeycloakClient.AccountView("ottan", "Anna", "Ott", "anna@test.local", enabled = true, passwordPending = true))
  }

  "RegisterEeg with a list of accounts" should {
    "set up exactly the listed accounts and report the result per account" in {
      val kc = new AccountKeycloak(existing = Set("linked@test.local"), failing = Set("fails@test.local")) {
        override def createUser(user: KeycloakClient.User, tenant: String,
                                userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): Unit =
          throw new RuntimeException("the contact must not get a login")
      }
      val service = testKit.spawn(RegisterService(kc))
      val probe = testKit.createTestProbe[Command]()
      val withAccounts = eeg(online = false, PontonCommType.NONE).copy(accounts = Some(List(
        AccountUser("Neu", "Account", "new@test.local"),
        AccountUser("Alt", "Account", "linked@test.local"),
        AccountUser("Kaputt", "Account", "fails@test.local"),
        AccountUser("Ohne", "Mail", "keine-mail"),
        AccountUser("Neu", "Account", "NEW@test.local"))))

      service ! RegisterEeg(withAccounts, Nil, probe.ref)

      val reply = probe.expectMessageType[EegRegistered](10.seconds)
      reply.code shouldBe 201
      reply.accounts.map(r => (r.email, r.status)) shouldBe List(
        ("new@test.local", "created"), ("linked@test.local", "linked"), ("fails@test.local", "failed"), ("keine-mail", "failed"))
      kc.created.size shouldBe 1
    }
  }

  "RegisterEeg of a tenant the backend already knows" should {
    // every Keycloak call fails the test: the new admin must not get the community (261015-ca1)
    def untouchedKeycloak: KeycloakClient = new KeycloakClient(null, null) {
      private def unexpected = throw new AssertionError("no Keycloak call expected")
      override protected def searchUsersByEmail(email: String): java.util.List[org.keycloak.representations.idm.UserRepresentation] =
        unexpected
      override def getUserId(email: String): Try[String] = unexpected
      override def getGroups: List[org.keycloak.representations.idm.GroupRepresentation] = unexpected
      override def createUser(user: KeycloakClient.User, tenant: String,
                              userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): Unit = unexpected
      override def ensureAccount(tenant: String, user: KeycloakClient.User,
                                 userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): at.ourproject.keycloak.AccountStatus.Value = unexpected
    }

    def refused(registration: Eeg) = {
      PontonStub.registered.clear()
      EegStub.status = EegExistsStatus
      try {
        val service = testKit.spawn(RegisterService(untouchedKeycloak))
        val probe = testKit.createTestProbe[Command]()

        service ! RegisterEeg(registration, Nil, probe.ref)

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

        service ! RegisterEeg(eeg(online = true, PontonCommType.KEP), Nil, probe.ref)

        probe.expectMessage(10.seconds, EegRegisterError(501, "Creating Tenant failed!"))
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

        service ! RegisterEeg(eeg(online = true, PontonCommType.KEP), Nil, probe.ref)

        probe.expectMessage(10.seconds, EegRegisterError(501, "Creating Tenant failed!"))
        PontonStub.registered.size shouldBe 0
      } finally EegStub.status = 201
    }
  }

  "RegisterEeg with a list and an invalid tenant" should {
    "be refused before the community is registered" in {
      EegStub.registered.clear()
      val service = testKit.spawn(RegisterService(new AccountKeycloak(existing = Set.empty)))
      val probe = testKit.createTestProbe[Command]()

      service ! RegisterEeg(eeg(online = false, PontonCommType.NONE).copy(tenant = "TE 100002",
        accounts = Some(List(AccountUser("Neu", "Account", "new@test.local")))), Nil, probe.ref)

      probe.expectMessage(10.seconds, EegRegisterError(400, "Tenant ungültig"))
      EegStub.registered.size shouldBe 0
    }
  }

  "AddAccount" should {
    "reply 200 with the result" in {
      val service = testKit.spawn(RegisterService(new AccountKeycloak(existing = Set("linked@test.local"))))
      val probe = testKit.createTestProbe[Command]()

      service ! AddAccount("TE100002", AccountUser("Alt", "Account", "linked@test.local"), AccountGroups, probe.ref)
      probe.expectMessage(10.seconds, AddAccountResponse(200, AccountResult("linked@test.local", "linked", "")))
    }

    "reply 400 for invalid input or a missing tenant, 500 when Keycloak fails" in {
      val service = testKit.spawn(RegisterService(new AccountKeycloak(existing = Set.empty, failing = Set("fails@test.local"))))
      val probe = testKit.createTestProbe[Command]()

      service ! AddAccount("TE100002", AccountUser("", "Account", "x@test.local"), AccountGroups, probe.ref)
      probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe 400
      service ! AddAccount(" ", AccountUser("Neu", "Account", "x@test.local"), AccountGroups, probe.ref)
      probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe 400
      service ! AddAccount("""TE100002","RC999999""", AccountUser("Neu", "Account", "x@test.local"), AccountGroups, probe.ref)
      probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe 400
      service ! AddAccount("TE100002", AccountUser("Kaputt", "Account", "fails@test.local"), AccountGroups, probe.ref)
      probe.expectMessageType[AddAccountResponse](10.seconds).status shouldBe 500
      service ! AddAccount("TE100002", AccountUser("Mit", "Glied", "member@test.local"), AccountGroups, probe.ref)
      val refused = probe.expectMessageType[AddAccountResponse](10.seconds)
      refused.status shouldBe 409
      refused.result.message shouldBe KeycloakClient.LessRights
    }
  }

  "ListAccounts" should {
    "reply with the accounts, or 500 when Keycloak fails" in {
      val service = testKit.spawn(RegisterService(new AccountKeycloak(existing = Set.empty)))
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
        PontonInfo("te100002", "secret", "eda.test", None, None, PontonCommType.MAIL), probe.ref)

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
        PontonInfo("te100002", "secret", "eda.test", None, None, PontonCommType.NONE), probe.ref)

      probe.expectMessage(10.seconds, PontonRegisterResponse(400, NoPontonSelected))
      PontonStub.registered.size shouldBe 0
      updated.get shouldBe false
    }
  }

  "AddTenantToUser" should {
    "reply 200 when Keycloak succeeds" in {
      val service = testKit.spawn(RegisterService(keycloak(() => ())))
      val probe = testKit.createTestProbe[Command]()

      service ! AddTenantToUser("TE100002", "user@test.local", probe.ref)
      probe.expectMessage(10.seconds, AddTenantToUserResponse(200))
    }

    "reply with an error and keep serving when Keycloak fails" in {
      val service = testKit.spawn(RegisterService(keycloak(() => throw new RuntimeException("keycloak down"))))
      val probe = testKit.createTestProbe[Command]()

      service ! AddTenantToUser("TE100002", "user@test.local", probe.ref)
      probe.expectMessage(10.seconds, AddTenantToUserResponse(500))

      // the actor is still alive and answers the next request
      service ! AddTenantToUser("TE100002", "user@test.local", probe.ref)
      probe.expectMessage(10.seconds, AddTenantToUserResponse(500))
    }
  }

  "RegisterService" should {
    "keep running after an exception escapes a message" in {
      // getUserId is called in the message handler itself; the first call throws out of it
      val calls = new java.util.concurrent.atomic.AtomicInteger(0)
      val throwingKeycloak = new KeycloakClient(null, null) {
        override def getUserId(email: String): Try[String] =
          if (calls.getAndIncrement() == 0) throw new RuntimeException("unexpected") else Success("user-id")
        override def addTenantToUser(userId: String, tenant: String): Unit = ()
      }
      val service = testKit.spawn(RegisterService(throwingKeycloak))
      val probe = testKit.createTestProbe[Command]()

      // the message, because error lines of other tests carry their RuntimeException too
      LoggingTestKit.error[RuntimeException].withMessageContains("unexpected").expect {
        service ! AddTenantToUser("TE100002", "user@test.local", probe.ref)
      }(testKit.system)
      probe.expectNoMessage(500.millis)

      service ! AddTenantToUser("TE100002", "user@test.local", probe.ref)
      probe.expectMessage(10.seconds, AddTenantToUserResponse(200))
    }
  }

  "the error lines" should {
    "carry the exception and no Keycloak user id" in {
      val service = testKit.spawn(RegisterService(keycloak(() => throw new IllegalStateException("keycloak down"))))
      val probe = testKit.createTestProbe[Command]()

      LoggingTestKit.error[IllegalStateException]
        .withMessageContains("Adding tenant TE100002")
        .withCustom(event => !event.message.contains("user-id") && !event.message.contains("keycloak down"))
        .expect {
          service ! AddTenantToUser("TE100002", "user@test.local", probe.ref)
        }(testKit.system)
      probe.expectMessage(10.seconds, AddTenantToUserResponse(500))
    }

    "carry the exception of a failed Keycloak step of a registration" in {
      val service = testKit.spawn(RegisterService(failingKeycloak))
      val probe = testKit.createTestProbe[Command]()

      LoggingTestKit.error[IllegalStateException]
        .withMessageContains("Setting up an account for tenant TE100002 failed")
        .expect {
          service ! RegisterEeg(eeg(online = false, PontonCommType.NONE), Nil, probe.ref)
        }(testKit.system)
      probe.expectMessageType[EegRegistered](10.seconds).accounts.map(_.status) shouldBe List("failed")
    }

    "keep the fields of the request the message was created in, in the actor" in {
      val service = testKit.spawn(RegisterService(keycloak(() => throw new IllegalStateException("keycloak down"))))
      val probe = testKit.createTestProbe[Command]()

      LoggingTestKit.error[IllegalStateException].withMdc(RequestFields).expect {
        service ! LogContext.scoped(RequestFields)(AddTenantToUser("TE100002", "user@test.local", probe.ref))
      }(testKit.system)
    }

    "keep the fields of the request in the callback of a registration" in {
      val service = testKit.spawn(RegisterService(failingKeycloak))
      val probe = testKit.createTestProbe[Command]()

      LoggingTestKit.error[IllegalStateException].withMdc(RequestFields).expect {
        service ! LogContext.scoped(RequestFields)(RegisterEeg(eeg(online = false, PontonCommType.NONE), Nil, probe.ref))
      }(testKit.system)
    }
  }
}
