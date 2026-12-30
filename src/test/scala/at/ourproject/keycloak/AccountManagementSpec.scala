package at.ourproject.keycloak

import at.ourproject.keycloak.AccountManagement._
import at.ourproject.keycloak.KeycloakClient.{AccountRefused, AccountUnknown}
import org.keycloak.admin.client.resource.{RoleMappingResource, RoleScopeResource, UserResource, UsersResource}
import org.keycloak.representations.idm.{RoleRepresentation, UserRepresentation}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters._

class AccountManagementSpec extends AnyWordSpecLike with Matchers {

  private def proxy[T](iface: Class[T])(answer: PartialFunction[(String, List[AnyRef]), Any]): T =
    Proxy.newProxyInstance(iface.getClassLoader, Array[Class[_]](iface), new InvocationHandler {
      override def invoke(p: AnyRef, m: Method, args: Array[AnyRef]): AnyRef =
        answer((m.getName, Option(args).map(_.toList).getOrElse(Nil))).asInstanceOf[AnyRef]
    }).asInstanceOf[T]

  private def user(name: String, tenants: String*): UserRepresentation = {
    val u = new UserRepresentation()
    u.setId(s"id-$name")
    u.setUsername(name)
    u.setFirstName("Anna")
    u.setLastName("Ott")
    u.setEmail(s"$name@test.local")
    u.setEmailVerified(false)
    u.setEnabled(true)
    u.setRequiredActions(java.util.List.of("UPDATE_PASSWORD"))
    val attributes = new java.util.HashMap[String, java.util.List[String]](java.util.Map.of("other", java.util.List.of("x")))
    if (tenants.nonEmpty) attributes.put("tenant", tenants.asJava)
    u.setAttributes(attributes)
    u
  }

  /** Keycloak with these accounts; records the updates and logouts. `roles` answers with the effective realm roles. */
  private class Accounts(all: List[UserRepresentation], roles: String => List[String] = _ => List("offline_access"),
                         onUpdate: => Unit = (), onLogout: => Unit = ()) extends KeycloakClient(null, null) {
    val updated = ListBuffer[UserRepresentation]()
    val loggedOut = ListBuffer[String]()
    val searches = ListBuffer[List[AnyRef]]()

    private def role(name: String) = { val r = new RoleRepresentation(); r.setName(name); r }
    private def resource(u: UserRepresentation): UserResource = proxy(classOf[UserResource]) {
      case ("toRepresentation", _) => u
      case ("update", List(changed: UserRepresentation)) => onUpdate; updated += changed; null
      case ("logout", _) => onLogout; loggedOut += u.getId; null
      case ("roles", _) => proxy(classOf[RoleMappingResource]) {
        case ("realmLevel", _) => proxy(classOf[RoleScopeResource]) {
          case ("listEffective", _) => roles(u.getUsername).map(role).asJava
        }
      }
    }
    override protected def users: UsersResource = proxy(classOf[UsersResource]) {
      case ("searchByUsername", List(name, java.lang.Boolean.TRUE)) => all.filter(_.getUsername == name).asJava
      case ("get", List(id)) => resource(all.find(_.getId == id).get)
      case ("list", List(first: Integer, max: Integer)) => all.slice(first, first + max).asJava
      case ("search", args) => searches += args; all.take(args(2).asInstanceOf[Integer]).asJava
    }
  }

  private def refusal(body: => Any): String = (the[AccountRefused] thrownBy body).getMessage

  private def tenantOf(u: UserRepresentation) = Option(u.getAttributes.get("tenant")).map(_.asScala.toList)

  "removeTenant" should {
    "take only this community and keep everything else" in {
      val kc = new Accounts(List(user("ottan", """["RC100001","GC100002-001","GC100002-002"]""")))
      kc.removeTenant("gc100002-001", "ottan") shouldBe Some("id-ottan")
      val u = kc.updated.loneElement
      tenantOf(u) shouldBe Some(List("""["RC100001","GC100002-002"]"""))
      u.getAttributes.get("other") shouldBe java.util.List.of("x")
      u.getRequiredActions shouldBe java.util.List.of("UPDATE_PASSWORD")
      u.isEnabled shouldBe true
    }

    "leave the account without the attribute when it was the last community" in {
      val kc = new Accounts(List(user("ottan", """["RC100001"]""")))
      kc.removeTenant("RC100001", "ottan") shouldBe Some("id-ottan")
      tenantOf(kc.updated.loneElement) shouldBe None
    }

    "change nothing when the account does not have the community (any more)" in {
      val kc = new Accounts(List(user("ottan", """["GC100002-001"]"""), user("leer")))
      kc.removeTenant("GC100002", "ottan") shouldBe None
      kc.removeTenant("RC100001", "leer") shouldBe None
      kc.updated shouldBe empty
    }

    "refuse an unknown username" in {
      refusal(new Accounts(Nil).removeTenant("RC100001", "ottan")) shouldBe AccountUnknown
    }
  }

  "withoutTenant" should {
    "keep the form the communities are stored in" in {
      withoutTenant(List("\"RC100100\"", "\"GC106668\""), "gc106668") shouldBe List("\"RC100100\"")
      withoutTenant(List("RC100100", "RC100200"), "RC100100") shouldBe List("RC100200")
      withoutTenant(List("""["RC100100","RC100200"]""", "\"RC100100\""), "RC100100") shouldBe List("""["RC100200"]""")
    }
  }

  "setLocked" should {
    "disable the account and end its sessions" in {
      val kc = new Accounts(List(user("ottan", """["RC100001"]""")))
      kc.setLocked("ottan", locked = true) shouldBe Some("id-ottan")
      kc.updated.loneElement.isEnabled shouldBe false
      kc.loggedOut shouldBe List("id-ottan")
    }

    "enable it again without a logout" in {
      val locked = user("ottan")
      locked.setEnabled(false)
      val kc = new Accounts(List(locked))
      kc.setLocked("ottan", locked = false) shouldBe Some("id-ottan")
      kc.updated.loneElement.isEnabled shouldBe true
      kc.loggedOut shouldBe empty
    }

    "change nothing when the account already is in that state" in {
      val kc = new Accounts(List(user("ottan")))
      kc.setLocked("ottan", locked = false) shouldBe None
      kc.updated shouldBe empty
    }

    "count as locked when only ending the sessions fails" in {
      val kc = new Accounts(List(user("ottan")), onLogout = throw new jakarta.ws.rs.InternalServerErrorException("down"))
      kc.setLocked("ottan", locked = true) shouldBe Some("id-ottan")
    }
  }

  "updateAccount" should {
    "change names and e-mail, confirm the new address and keep the username" in {
      val kc = new Accounts(List(user("ottan", """["RC100001"]""")))
      kc.updateAccount("ottan", "Anne", "Otto", "neu@test.local") shouldBe Some("id-ottan")
      val u = kc.updated.loneElement
      (u.getFirstName, u.getLastName, u.getEmail, u.getUsername) shouldBe (("Anne", "Otto", "neu@test.local", "ottan"))
      u.isEmailVerified shouldBe true
      tenantOf(u) shouldBe Some(List("""["RC100001"]"""))
      u.getRequiredActions shouldBe java.util.List.of("UPDATE_PASSWORD")
    }

    "not confirm an address it does not change" in {
      val kc = new Accounts(List(user("ottan")))
      kc.updateAccount("ottan", "Anne", "Ott", "OTTAN@test.local")
      kc.updated.loneElement.isEmailVerified shouldBe false
    }

    "change nothing when all values are the same" in {
      val kc = new Accounts(List(user("ottan")))
      kc.updateAccount("ottan", "Anna", "Ott", "ottan@test.local") shouldBe None
      kc.updated shouldBe empty
    }

    "say why Keycloak refused the change" in {
      def answering(e: => Throwable) = new Accounts(List(user("ottan")), onUpdate = throw e)
      refusal(answering(new jakarta.ws.rs.ClientErrorException(409)).updateAccount("ottan", "A", "O", "b@test.local")) shouldBe EmailInUse
      refusal(answering(new jakarta.ws.rs.BadRequestException()).updateAccount("ottan", "<", "O", "b@test.local")) shouldBe DataRefused
      a[jakarta.ws.rs.ForbiddenException] should be thrownBy
        answering(new jakarta.ws.rs.ForbiddenException()).updateAccount("ottan", "A", "O", "b@test.local")
    }
  }

  "a protected account" should {
    def changes(kc: KeycloakClient, name: String): Seq[() => Any] = Seq(
      () => kc.removeTenant("RC100001", name), () => kc.setLocked(name, locked = true),
      () => kc.updateAccount(name, "A", "O", "b@test.local"))

    "not be changed" in {
      val kc = new Accounts(List(user("super", """["RC100001"]"""), user("service-account-api")),
        roles = name => if (name == "super") List("offline_access", "superuser") else Nil)
      (changes(kc, "super") ++ changes(kc, "service-account-api")).foreach(c => refusal(c()) shouldBe ProtectedAccount)
      kc.updated shouldBe empty
      kc.loggedOut shouldBe empty
    }

    "be assumed when the roles cannot be read: nothing is changed, the list shows it as protected" in {
      val kc = new Accounts(List(user("ottan", """["RC100001"]""")), roles = _ => throw new jakarta.ws.rs.ForbiddenException())
      changes(kc, "ottan").foreach(c => a[jakarta.ws.rs.ForbiddenException] should be thrownBy c())
      kc.updated shouldBe empty
      kc.listAccounts("RC100001").loneElement.`protected` shouldBe true
    }
  }

  "a LinkageError from the Keycloak admin client" should {
    "be a RuntimeException for the service" in {
      val broken = new NoClassDefFoundError("org/jboss/resteasy/Missing")
      val kc = new Accounts(List(user("ottan")), onUpdate = throw broken)
      (the[RuntimeException] thrownBy kc.setLocked("ottan", locked = true)).getCause shouldBe broken
    }
  }

  "listAccounts" should {
    "name all communities of each account of the community" in {
      val kc = new Accounts(List(user("ottan", "\"RC100002\"", "\"RC100001\""), user("fremd", """["RC100003"]""")),
        roles = _ => List("superuser"))
      val a = kc.listAccounts("rc100001").loneElement
      (a.username, a.tenants, a.`protected`) shouldBe (("ottan", List("RC100001", "RC100002"), true))
    }
  }

  "searchAccounts" should {
    "look for each word anywhere, with the attributes, and find accounts without a community" in {
      val kc = new Accounts(List(user("ottan"), user("huberma", """["RC100001"]""")))
      val found = kc.searchAccounts(" anna  *ott\" ")
      kc.searches.loneElement shouldBe List("*anna* *ott*", Integer.valueOf(0), Integer.valueOf(51), java.lang.Boolean.FALSE)
      found.accounts.map(a => a.username -> a.tenants).toMap shouldBe Map("ottan" -> Nil, "huberma" -> List("RC100001"))
      found.more shouldBe false
    }

    "answer with 50 accounts at most and say that there are more" in {
      val found = new Accounts((1 to 51).map(i => user(s"u$i")).toList).searchAccounts("test")
      found.accounts should have size 50
      found.more shouldBe true
      new Accounts((1 to 50).map(i => user(s"u$i")).toList).searchAccounts("test").more shouldBe false
    }
  }

  private implicit class Lone[T](items: Iterable[T]) {
    def loneElement: T = { items should have size 1; items.head }
  }
}
