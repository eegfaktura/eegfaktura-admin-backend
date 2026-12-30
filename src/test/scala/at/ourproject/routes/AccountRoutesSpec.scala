package at.ourproject.routes

import at.ourproject.keycloak.AccountManagement.AccountSearch
import at.ourproject.keycloak.KeycloakClient.AccountView
import at.ourproject.services.AccountService._
import at.ourproject.services.RegisterService.Command
import at.ourproject.testsupport.RouteCalls
import at.ourproject.testsupport.RouteCalls.{call, json, post}
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.{ExecutionContext, Future}

class AccountRoutesSpec extends AnyWordSpecLike with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit("AccountRoutesSpec", ConfigFactory.load())
  private implicit val system: ActorSystem[Nothing] = testKit.system
  private implicit val ec: ExecutionContext = system.executionContext

  override def afterAll(): Unit = testKit.shutdownTestKit()

  /** The routes with a node that answers every change with `code`; `received` holds what reached it. */
  private class Fixture(code: Int = 200, roles: Set[String] = Set(RoleDirectives.SuperuserRole)) {
    val received = new ConcurrentLinkedQueue[Any]()
    private val anna = AccountView("ottan", "Anna", "Ott", "anna@test.local", enabled = true, passwordPending = false, List("TE100002"), `protected` = true)
    private val node = testKit.spawn(Behaviors.receiveMessage[Command] { message =>
      message match {
        case ResendPasswordMail(tenant, name, by, to) => received.add(("mail", tenant, name, by)); to ! AccountReply(code, "text")
        case RemoveAccount(tenant, name, by, to) => received.add(("remove", tenant, name, by)); to ! AccountReply(code, "text")
        case LockAccount(name, locked, by, to) => received.add(("lock", name, locked, by)); to ! AccountReply(code, "text")
        case UpdateAccount(name, first, last, email, by, to) => received.add(("update", name, first, last, email, by)); to ! AccountReply(code, "text")
        case SearchAccounts(text, to) => received.add(("search", text)); to ! SearchReply(code, AccountSearch(List(anna), more = true), "text")
        case _ =>
      }
      Behaviors.same
    })
    val route = new RegistrationRoutes(
      if (roles(RoleDirectives.SuperuserRole)) RouteCalls.superuser
      else _ => Future.successful(Some(AuthenticatedUser("sub", None, None, roles))), node).route
  }

  private val changes = Seq(
    post("/eeg/passwordMail?tenant=TE100002", """{"username":"ottan"}""") -> (("mail", "TE100002", "ottan", "sub")),
    post("/eeg/account/remove?tenant=TE100002", """{"username":"ottan"}""") -> (("remove", "TE100002", "ottan", "sub")),
    post("/eeg/account/lock", """{"username":"ottan","locked":true}""") -> (("lock", "ottan", true, "sub")),
    post("/eeg/account/update", """{"username":"ottan","firstname":"Anna","lastname":"Ott","email":"a@test.local"}""") ->
      (("update", "ottan", "Anna", "Ott", Some("a@test.local"), "sub")),
    post("/eeg/account/update", """{"username":"ottan","firstname":"Anna","lastname":"Ott"}""") -> (("update", "ottan", "Anna", "Ott", None, "sub")))
  private val search = post("/eeg/accounts/search", """{"text":"anna ott"}""")

  "the account changes" should {
    "pass the input and the caller's Keycloak id on" in {
      changes.foreach { case (request, expected) =>
        val f = new Fixture()
        call(f.route, request)._1 shouldBe StatusCodes.OK
        f.received.toArray.toList shouldBe List(expected)
      }
    }

    "answer with the status, code and message of the service" in {
      Seq(400 -> StatusCodes.BadRequest, 409 -> StatusCodes.Conflict, 502 -> StatusCodes.BadGateway).foreach { case (code, expected) =>
        val route = new Fixture(code).route
        changes.map(_._1).foreach { request =>
          val (status, body) = call(route, request)
          status shouldBe expected
          (json(body).hcursor.get[Int]("code"), json(body).hcursor.get[String]("message")) shouldBe ((Right(code), Right("text")))
        }
      }
    }
  }

  "POST /eeg/accounts/search" should {
    "answer with the accounts, their communities and whether they are protected" in {
      val f = new Fixture()
      val (status, body) = call(f.route, search)
      status shouldBe StatusCodes.OK
      f.received.toArray.toList shouldBe List(("search", "anna ott"))
      json(body).hcursor.get[Boolean]("more") shouldBe Right(true)
      val account = json(body).hcursor.downField("accounts").downArray
      (account.get[List[String]]("tenants"), account.get[Boolean]("protected")) shouldBe ((Right(List("TE100002")), Right(true)))
    }

    "answer with the reason when the service refuses" in {
      val (status, body) = call(new Fixture(400).route, search)
      status shouldBe StatusCodes.BadRequest
      json(body).hcursor.get[String]("message") shouldBe Right("text")
    }
  }

  "all account routes" should {
    "refuse a caller without a token or without the role superuser" in {
      val noRole = new Fixture(roles = Set.empty)
      (search +: changes.map(_._1)).foreach { request =>
        call(new Fixture().route, request.withHeaders(Nil))._1 shouldBe StatusCodes.Unauthorized
        call(noRole.route, request)._1 shouldBe StatusCodes.Forbidden
      }
      noRole.received shouldBe empty
    }
  }
}
