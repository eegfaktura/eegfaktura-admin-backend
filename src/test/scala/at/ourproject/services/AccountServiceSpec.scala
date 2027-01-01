package at.ourproject.services

import at.ourproject.keycloak.AccountManagement.{AccountSearch, EmailInUse}
import at.ourproject.keycloak.KeycloakClient
import at.ourproject.services.AccountService._
import at.ourproject.services.RegisterService.Command
import at.ourproject.testsupport.{LogCapture, UnexpectedAccounts}
import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.actor.typed.ActorRef
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters._

class AccountServiceSpec extends AnyWordSpec with Matchers {

  /** `ottan` is changed, `gleich` needs no change, `refused` is refused, `broken` fails. */
  private class Accounts extends UnexpectedAccounts {
    val calls = ListBuffer[String]()
    private def answer(username: String, call: String): Option[String] = username match {
      case "refused" => throw new KeycloakClient.AccountRefused(EmailInUse)
      case "broken" => throw new RuntimeException("keycloak down")
      case "linkage" => throw new NoClassDefFoundError("org/jboss/resteasy/Missing")
      case "gleich" => None
      case _ => calls += call; Some(s"id-$username")
    }
    override def resendPasswordMail(tenant: String, username: String): String = answer(username, s"mail $tenant $username").get
    override def removeTenant(tenant: String, username: String): Option[String] = answer(username, s"remove $tenant $username")
    override def setLocked(username: String, locked: Boolean): Option[String] = answer(username, s"locked=$locked $username")
    override def updateAccount(username: String, firstname: String, lastname: String, email: Option[String]): Option[String] =
      answer(username, s"update $username $firstname $lastname ${email.getOrElse("-")}")
    override def searchAccounts(text: String): AccountSearch =
      if (text == "broken") throw new NoClassDefFoundError("org/jboss/resteasy/Missing") else AccountSearch(Nil, more = true)
  }

  private def ask(kc: Accounts)(request: ActorRef[Command] => Request): Command = {
    val inbox = TestInbox[Command]()
    handle(kc, request(inbox.ref))
    inbox.receiveMessage()
  }

  private def changes(username: String): Seq[ActorRef[Command] => Request] = Seq(
    ResendPasswordMail("TE100002", username, "support-1", _),
    RemoveAccount("TE100002", username, "support-1", _),
    LockAccount(username, locked = true, "support-1", _),
    LockAccount(username, locked = false, "support-1", _),
    UpdateAccount(username, " Anna ", " Ott ", Some(" anna@test.local "), "support-1", _))

  "a change" should {
    "reach Keycloak with trimmed values and write one line with both Keycloak ids and nothing else about the persons" in {
      val kc = new Accounts
      LogCapture("at.ourproject.account") { log =>
        changes(" ottan ").foreach(ask(kc)(_) shouldBe AccountReply(200, ""))
        kc.calls shouldBe List("mail TE100002 ottan", "remove TE100002 ottan", "locked=true ottan", "locked=false ottan",
          "update ottan Anna Ott anna@test.local")
        log.events.map(_.getKeyValuePairs.asScala.map(p => p.key -> p.value).toMap) shouldBe
          List("password_mail", "remove", "lock", "unlock", "update").map(action => Map("event.action" -> s"account.$action",
            "event.outcome" -> "success", "user.id" -> "support-1", "user.target.id" -> "id-ottan"))
        log.events.map(_.getFormattedMessage).toSet shouldBe Set("Account changed")
      }
    }

    "answer 200 without a line when there was nothing to change" in {
      LogCapture("at.ourproject.account") { log =>
        changes("gleich").tail.foreach(ask(new Accounts)(_) shouldBe AccountReply(200, ""))
        log.events shouldBe empty
      }
    }

    "answer 409 with the reason or 502, without a line" in {
      LogCapture("at.ourproject.account") { log =>
        changes("refused").foreach(ask(new Accounts)(_) shouldBe AccountReply(409, EmailInUse))
        // a LinkageError too (platform#190): it must not end the actor
        Seq("broken", "linkage").foreach { name =>
          changes(name).map(ask(new Accounts)(_)) shouldBe AccountReply(502, PasswordMailFailed) +: Seq.fill(4)(AccountReply(502, ChangeFailed))
        }
        log.events shouldBe empty
      }
    }

    "answer 400 for a missing username, a bad tenant, name or e-mail" in {
      val kc = new Accounts
      val bad = changes(" ") ++ Seq[ActorRef[Command] => Request](
        ResendPasswordMail("TE 100002", "ottan", "support-1", _),
        RemoveAccount("", "ottan", "support-1", _),
        UpdateAccount("ottan", "Anna", " ", None, "support-1", _),
        UpdateAccount("ottan", "Anna", "Ott", Some("anna"), "support-1", _))
      bad.foreach(ask(kc)(_).asInstanceOf[AccountReply].code shouldBe 400)
      kc.calls shouldBe empty
    }
  }

  "SearchAccounts" should {
    "answer with the accounts, or say why not" in {
      ask(new Accounts)(SearchAccounts("ott", _)) shouldBe SearchReply(200, AccountSearch(Nil, more = true))
      ask(new Accounts)(SearchAccounts("broken", _)) shouldBe SearchReply(502, AccountSearch(Nil, more = false), SearchFailed)
    }

    "need 3 characters, not counting blanks and Keycloak's wildcards" in {
      Seq("", " ot ", "o t", "***", "ot*\"").foreach { text =>
        ask(new Accounts)(SearchAccounts(text, _)) shouldBe SearchReply(400, AccountSearch(Nil, more = false), SearchTooShort)
      }
    }
  }
}
