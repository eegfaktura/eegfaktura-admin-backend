package at.ourproject.keycloak

import at.ourproject.testsupport.Stub
import org.keycloak.representations.idm.UserRepresentation
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class KeycloakClientSpec extends AnyWordSpecLike with Matchers {

  // buildUsername uses neither the admin client nor the config
  private val client = new KeycloakClient(null, null)

  "ensureAccount" should {
    // records what ensureAccount does instead of calling Keycloak
    class Recording(search: String => java.util.List[UserRepresentation]) extends KeycloakClient(null, null) {
      val calls = scala.collection.mutable.ListBuffer[String]()
      override protected def searchUsersByEmail(email: String): java.util.List[UserRepresentation] = search(email)
      override def createUser(user: KeycloakClient.User, tenant: String,
                              userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): (String, Boolean) = {
        calls += s"create ${user.username.getOrElse("-")} $tenant"
        ("user-1", true)
      }
      override def configureUser(userId: String, tenant: String, userInfo: KeycloakClient.User,
                                 userGroups: List[org.keycloak.representations.idm.GroupRepresentation]): KeycloakClient.EnsuredAccount = {
        calls += s"configure $userId $tenant"
        KeycloakClient.EnsuredAccount(AccountStatus.linked, userId)
      }
    }
    val person = KeycloakClient.User(None, "Maria", "Muster", "a@test.local", None)

    "create an account with the tenant when no user has the e-mail" in {
      val kc = new Recording(_ => java.util.List.of())
      kc.ensureAccount("GC123456-001", person, Nil) shouldBe KeycloakClient.EnsuredAccount(AccountStatus.created, "user-1", mailFailed = true)
      kc.calls shouldBe List("create - GC123456-001")
    }

    "create the account with the username it is given" in {
      val kc = new Recording(_ => java.util.List.of())
      kc.ensureAccount("RC100001", person.copy(username = Some("maria")), Nil).status shouldBe AccountStatus.created
      kc.calls shouldBe List("create maria RC100001")
    }

    "link the existing account" in {
      val user = new UserRepresentation()
      user.setId("user-1")
      val kc = new Recording(_ => java.util.List.of(user))
      kc.ensureAccount("GC123456-001", person, Nil) shouldBe KeycloakClient.EnsuredAccount(AccountStatus.linked, "user-1")
      kc.calls shouldBe List("configure user-1 GC123456-001")
    }

    "pass a Keycloak error on instead of creating a second account" in {
      val kc = new Recording(_ => throw new jakarta.ws.rs.ProcessingException("keycloak down"))
      a[jakarta.ws.rs.ProcessingException] should be thrownBy kc.ensureAccount("RC100001", person, Nil)
      kc.calls shouldBe empty
    }
  }

  // A broken classpath (platform#190) surfaces as a LinkageError from the admin client; it has to end up as before
  // (an error of the account, not an exception that leaves the per-account Try of RegisterService).
  "a LinkageError from the Keycloak admin client" should {
    import org.keycloak.admin.client.resource.{RealmResource, UserResource, UsersResource}

    val broken = new NoClassDefFoundError("org/jboss/resteasy/Missing")
    val person = KeycloakClient.User(None, "Maria", "Muster", "a@test.local", None)

    // a verified account without a community; the other calls of configureUser answer nothing
    def userResource(failing: String): UserResource = Stub(classOf[UserResource]) {
      case (`failing`, _) => throw broken
      case ("toRepresentation", _) =>
        val u = new UserRepresentation()
        u.setEmailVerified(true)
        u.setEnabled(true)
        u
      case ("groups" | "credentials", _) => java.util.List.of()
      case _ => null
    }

    def client(onUsers: UsersResource, onRealm: RealmResource = null) = new KeycloakClient(null, null) {
      override protected def users: UsersResource = onUsers
      override protected def realm: RealmResource = onRealm
    }

    "be an error of the account when configuring it fails" in {
      val kc = client(Stub(classOf[UsersResource]) { case ("get", _) => throw broken })
      val e = the[RuntimeException] thrownBy kc.configureUser("user-1", "RC100001", person, Nil)
      e.getCause shouldBe broken
    }

    "leave the account as it is when its credentials cannot be read" in {
      val kc = client(Stub(classOf[UsersResource]) { case ("get", _) => userResource("credentials") })
      kc.configureUser("user-1", "RC100001", person, Nil).mailFailed shouldBe false
    }

    "not fail the account when the set-password mail cannot be sent, but say so" in {
      val kc = client(Stub(classOf[UsersResource]) { case ("get", _) => userResource("executeActionsEmail") })
      kc.configureUser("user-1", "RC100001", person, Nil).mailFailed shouldBe true
    }

    "fail the account when its first password cannot be set: without it no mail can be sent later" in {
      val kc = client(Stub(classOf[UsersResource]) { case ("get", _) => userResource("resetPassword") })
      a[RuntimeException] should be thrownBy kc.configureUser("user-1", "RC100001", person, Nil)
    }

    "be a RuntimeException when the groups are read" in {
      val kc = client(null, Stub(classOf[RealmResource]) { case ("groups", _) => throw broken })
      val e = the[RuntimeException] thrownBy kc.getGroups
      e.getCause shouldBe broken
    }
  }

  "linking an account" should {
    import org.keycloak.admin.client.resource.{UserResource, UsersResource}
    val group = new org.keycloak.representations.idm.GroupRepresentation()
    group.setId("g-1"); group.setName("EEG_ADMIN")

    // an account without community, group and credentials; `failing` is the call that fails, `calls` the changes in order
    class Account(failing: String = "") extends KeycloakClient(null, null) {
      val calls = scala.collection.mutable.ListBuffer[String]()
      private var actions = List.empty[String]
      private def changed(call: String, name: String): AnyRef =
        if (name == failing) throw new jakarta.ws.rs.InternalServerErrorException("down") else { calls += call; null }
      override protected def users: UsersResource = Stub(classOf[UsersResource]) { case ("get", _) => Stub(classOf[UserResource]) {
        case ("toRepresentation", _) =>
          val u = new UserRepresentation()
          u.setEmailVerified(true)
          u.setEnabled(true)
          u.setRequiredActions(java.util.Arrays.asList(actions: _*))
          u
        case ("groups" | "credentials", _) => java.util.List.of()
        case ("joinGroup", _) => changed("group", "joinGroup")
        case ("resetPassword", _) => changed("password", "resetPassword"); actions = List("UPDATE_PASSWORD"); null
        case ("update", List(u: UserRepresentation)) =>
          changed(s"tenant ${u.getAttributes.get("tenant")} ${u.getRequiredActions}", "update")
        case ("executeActionsEmail", _) => changed("mail", "executeActionsEmail")
      } }
    }
    val person = KeycloakClient.User(None, "Maria", "Muster", "a@test.local", None)

    "give the community last and keep the pending password action" in {
      val kc = new Account()
      kc.configureUser("user-1", "RC100001", person, List(group))
      kc.calls shouldBe List("group", "password", """tenant [["RC100001"]] [UPDATE_PASSWORD]""", "mail")
    }

    "not give the community when a step before fails, so that it can be repeated" in {
      Seq("joinGroup", "resetPassword").foreach { step =>
        val kc = new Account(step)
        a[RuntimeException] should be thrownBy kc.configureUser("user-1", "RC100001", person, List(group))
        kc.calls.filter(_.startsWith("tenant")) shouldBe empty
      }
    }
  }

  "buildUsername" should {
    "take 6 characters of the last name and 2 of the first name" in {
      client.buildUsername("Maria", "Mustermann") shouldBe "MusterMa"
    }

    "normalise umlauts before cutting" in {
      client.buildUsername("Jörg", "Müllner") shouldBe "MuellnJö"
    }

    "not fail for a last name shorter than 6 characters" in {
      client.buildUsername("Anna", "Ott") shouldBe "OttAn"
    }

    "not fail for a first name shorter than 2 characters" in {
      client.buildUsername("A", "Huber") shouldBe "HuberA"
    }
  }

  "fallbackUsername" should {
    "take the first name and 2 characters of the last name" in {
      client.fallbackUsername("Maria", "Mustermann") shouldBe "MariaMu"
    }

    "not fail for a last name shorter than 2 characters" in {
      client.fallbackUsername("Maria", "O") shouldBe "MariaO"
    }
  }

  "usernameCandidates" should {
    "start with the username and then append 2 to 99" in {
      val candidates = KeycloakClient.usernameCandidates("MusterMa")
      candidates.take(3) shouldBe List("MusterMa", "MusterMa2", "MusterMa3")
      candidates.last shouldBe "MusterMa99"
      candidates should have size 99
    }
  }

  "createUser" should {
    import jakarta.ws.rs.core.Response
    import org.keycloak.admin.client.resource.{UserResource, UsersResource}

    // Keycloak with usernames that are taken; `created` holds the usernames of the new accounts
    class Taken(taken: String => Boolean, byEmail: List[UserRepresentation] = Nil, mailFails: Boolean = false) extends KeycloakClient(null, null) {
      val created = scala.collection.mutable.ListBuffer[String]()
      val groups = scala.collection.mutable.ListBuffer[java.util.List[String]]()
      override protected def users: UsersResource = Stub(classOf[UsersResource]) {
        case ("create", List(u: UserRepresentation)) if taken(u.getUsername) => Response.status(409).build()
        case ("create", List(u: UserRepresentation)) =>
          created += u.getUsername
          groups += u.getGroups
          Response.created(java.net.URI.create("http://keycloak/users/user-1")).build()
        case ("get", _) => Stub(classOf[UserResource]) {
          case ("executeActionsEmail", _) if mailFails => throw new jakarta.ws.rs.InternalServerErrorException("no SMTP")
          case _ => null
        }
        case (search, _) if search.startsWith("search") => java.util.Arrays.asList(byEmail: _*)
        case _ => null
      }
    }
    val person = KeycloakClient.User(None, "Maria", "Mustermann", "a@test.local", None)

    "create the tenth account with the same username prefix (platform#202)" in {
      val nine = KeycloakClient.usernameCandidates("MusterMa").take(9).toSet
      val kc = new Taken(nine)
      kc.createUser(person, "RC100001", Nil)
      kc.created shouldBe List("MusterMa10")
    }

    "create the account together with its groups" in {
      val group = new org.keycloak.representations.idm.GroupRepresentation()
      group.setPath("/EEG_ADMIN")
      val kc = new Taken(_ => false)
      kc.createUser(person, "RC100001", List(group))
      kc.groups shouldBe List(java.util.List.of("/EEG_ADMIN"))
    }

    "answer with the id and whether the set-password mail failed" in {
      new Taken(_ => false).createUser(person, "RC100001", Nil) shouldBe (("user-1", false))
      new Taken(_ => false, mailFails = true).createUser(person, "RC100001", Nil) shouldBe (("user-1", true))
      // with a password from the operator there is no mail
      new Taken(_ => false, mailFails = true).createUser(person.copy(password = Some("given")), "RC100001", Nil) shouldBe (("user-1", false))
    }

    "refuse with a readable message when no username is free" in {
      val e = the[KeycloakClient.AccountRefused] thrownBy new Taken(_ => true).createUser(person, "RC100001", Nil)
      e.getMessage shouldBe KeycloakClient.NoFreeUsername
    }

    "name the e-mail when another request created the account in the meantime" in {
      val other = new UserRepresentation()
      other.setId("user-2")
      val e = the[KeycloakClient.AccountRefused] thrownBy
        new Taken(_ => true, List(other)).createUser(person, "RC100001", Nil)
      e.getMessage shouldBe KeycloakClient.EmailTaken
    }

    "not replace a given username that is taken" in {
      val kc = new Taken(_ == "chosen")
      val e = the[RuntimeException] thrownBy kc.createUser(person.copy(username = Some("chosen")), "RC100001", Nil)
      e should not be a[KeycloakClient.AccountRefused]
      kc.created shouldBe empty
    }
  }

  "resendPasswordMail" should {
    import org.keycloak.admin.client.resource.{UserResource, UsersResource}

    // Keycloak with one account; `mails` holds the actions and the lifetime of each mail
    class OneAccount(enabled: Boolean = true, actions: List[String] = List("UPDATE_PASSWORD"), email: String = "anna@test.local",
                     onMail: => Unit = ()) extends KeycloakClient(null, null) {
      val mails = scala.collection.mutable.ListBuffer[(AnyRef, AnyRef)]()
      private val user = new UserRepresentation()
      user.setId("user-1")
      user.setUsername("ottan")
      user.setEmail(email)
      user.setEnabled(enabled)
      user.setAttributes(java.util.Map.of("tenant", java.util.List.of("""["RC100001"]""")))
      user.setRequiredActions(java.util.Arrays.asList(actions: _*))
      override protected def users: UsersResource = Stub(classOf[UsersResource]) {
        case ("searchByUsername", List("ottan", exact)) if exact == java.lang.Boolean.TRUE => java.util.List.of(user)
        case ("searchByUsername", _) => java.util.List.of()
        case ("get", List("user-1")) => Stub(classOf[UserResource]) {
          case ("toRepresentation", _) => user
          case ("executeActionsEmail", List(sent, lifespan)) => onMail; mails += sent -> lifespan; null
        }
      }
    }

    def refusal(kc: OneAccount, tenant: String = "RC100001", username: String = "ottan"): String = {
      val e = the[KeycloakClient.AccountRefused] thrownBy kc.resendPasswordMail(tenant, username)
      kc.mails shouldBe empty
      e.getMessage
    }

    "mail a link to set the password that is valid for 3 days" in {
      val kc = new OneAccount()
      kc.resendPasswordMail("rc100001", "ottan") shouldBe "user-1"
      kc.mails shouldBe List(java.util.List.of("UPDATE_PASSWORD") -> Integer.valueOf(259200))
    }

    "send nothing for an unknown account or one of another community" in {
      refusal(new OneAccount(), username = "otta") shouldBe AccountManagement.AccountGone
      refusal(new OneAccount(), tenant = "RC100002") shouldBe KeycloakClient.AccountUnknown
    }

    "send nothing when the account is disabled or the password is set" in {
      refusal(new OneAccount(enabled = false)) shouldBe KeycloakClient.AccountDisabled
      refusal(new OneAccount(actions = Nil)) shouldBe KeycloakClient.PasswordSet
    }

    "send nothing when the account has no e-mail" in {
      refusal(new OneAccount(email = null)) shouldBe KeycloakClient.NoEmail
    }

    "pass on that the mail could not be sent" in {
      val kc = new OneAccount(onMail = throw new jakarta.ws.rs.InternalServerErrorException("no SMTP"))
      a[jakarta.ws.rs.InternalServerErrorException] should be thrownBy kc.resendPasswordMail("RC100001", "ottan")
    }
  }

  "tenantAttribute" should {
    "write a JSON list that hasTenant reads back" in {
      val a = KeycloakClient.tenantAttribute(List("RC100001"))
      a shouldBe """["RC100001"]"""
      KeycloakClient.hasTenant(List(a), "rc100001") shouldBe true
    }
  }

  "hasTenant" should {
    "find the tenant in a JSON list, ignoring case" in {
      KeycloakClient.hasTenant(List("""["RC100001","GC100002-001"]"""), "gc100002-001") shouldBe true
    }

    "find the tenant in one value per tenant (JSON strings) and in plain values" in {
      KeycloakClient.hasTenant(List("\"RC100100\"", "\"GC106668\""), "GC106668") shouldBe true
      KeycloakClient.hasTenant(List("RC100100"), "RC100100") shouldBe true
    }

    "not match a tenant that only starts the same" in {
      KeycloakClient.hasTenant(List("""["RC1000011"]"""), "RC100001") shouldBe false
      KeycloakClient.hasTenant(List("""["GC100002-001"]"""), "GC100002") shouldBe false
      KeycloakClient.hasTenant(List("\"GC100002-001\""), "GC100002") shouldBe false
    }

    "be false without values" in {
      KeycloakClient.hasTenant(Nil, "RC100001") shouldBe false
      KeycloakClient.hasTenant(List(""), "RC100001") shouldBe false
    }
  }

  "withTenant" should {
    "start a JSON list" in {
      KeycloakClient.withTenant(Nil, "RC100001") shouldBe List("""["RC100001"]""")
    }

    "add to a JSON list" in {
      KeycloakClient.withTenant(List("""["RC100001"]"""), "RC100002") shouldBe List("""["RC100001","RC100002"]""")
    }

    "keep the other tenants when they are stored one value per tenant" in {
      KeycloakClient.withTenant(List("\"RC100100\"", "\"GC106668\""), "RC100200") shouldBe
        List("\"RC100100\"", "\"GC106668\"", "\"RC100200\"")
    }

    "add a JSON string to plain values, which the token mapper cannot read" in {
      KeycloakClient.withTenant(List("RC100100"), "RC100200") shouldBe List("RC100100", "\"RC100200\"")
    }

    "not add a tenant twice, ignoring case" in {
      KeycloakClient.withTenant(List("\"RC100100\""), "rc100100") shouldBe List("\"RC100100\"")
      KeycloakClient.withTenant(List("""["RC100100"]"""), "RC100100") shouldBe List("""["RC100100"]""")
    }
  }
}
