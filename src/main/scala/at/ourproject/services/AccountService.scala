package at.ourproject.services

import at.ourproject.keycloak.AccountManagement.AccountSearch
import at.ourproject.keycloak.{KeycloakAccounts, KeycloakClient}
import at.ourproject.logging.AccountLog
import at.ourproject.services.RegisterService.{Command, UpstreamFailed, invalidEmail, invalidName, validTenant}
import org.apache.pekko.actor.typed.ActorRef
import org.slf4j.{Logger, LoggerFactory}

import scala.util.{Failure, Success, Try}

/** The changes to existing accounts (platform#325, #326); `RegisterService` hands these messages over. */
object AccountService {

  /** by: the Keycloak id of the person who asked for the change, for the log. */
  sealed trait Request extends Command

  case class ResendPasswordMail(tenant: String, username: String, by: String, replyTo: ActorRef[Command]) extends Request
  /** Take the community from the account; its other communities stay. */
  case class RemoveAccount(tenant: String, username: String, by: String, replyTo: ActorRef[Command]) extends Request
  case class LockAccount(username: String, locked: Boolean, by: String, replyTo: ActorRef[Command]) extends Request
  /** email: None leaves the address as it is now, also when it changed since the operator loaded the account. */
  case class UpdateAccount(username: String, firstname: String, lastname: String, email: Option[String], by: String, replyTo: ActorRef[Command]) extends Request
  case class SearchAccounts(text: String, replyTo: ActorRef[Command]) extends Request

  /** code: 200, 400 (input), 409 (refused, message says why) or 502 (Keycloak). */
  case class AccountReply(code: Int, message: String) extends Command
  case class SearchReply(code: Int, result: AccountSearch, message: String = "") extends Command

  val log: Logger = LoggerFactory.getLogger(getClass)

  /** The fewest characters a search needs. */
  val MinSearch = 3

  val InputMissing = "EEG oder Benutzername fehlt oder ungültig"
  val SearchTooShort = s"Bitte mindestens $MinSearch Zeichen eingeben"
  val PasswordMailFailed = "Die Mail konnte nicht gesendet werden. Bitte später noch einmal versuchen."
  val ChangeFailed = "Keycloak hat die Änderung nicht bestätigt. Bitte den Account prüfen und noch einmal versuchen."
  val SearchFailed = "Die Suche ist fehlgeschlagen. Bitte später noch einmal versuchen."

  def handle(accounts: KeycloakAccounts, request: Request): Unit = request match {
    case ResendPasswordMail(tenant, username, by, replyTo) =>
      replyTo ! forTenant(tenant, username) { (t, name) =>
        change("password_mail", by, PasswordMailFailed)(Some(accounts.resendPasswordMail(t, name)))
      }
    case RemoveAccount(tenant, username, by, replyTo) =>
      replyTo ! forTenant(tenant, username) { (t, name) => change("remove", by)(accounts.removeTenant(t, name)) }
    case LockAccount(username, locked, by, replyTo) =>
      replyTo ! named(username) { name => change(if (locked) "lock" else "unlock", by)(accounts.setLocked(name, locked)) }
    case UpdateAccount(username, firstname, lastname, email, by, replyTo) =>
      replyTo ! named(username) { name =>
        invalidName(firstname, lastname).orElse(email.flatMap(invalidEmail)).fold(
          change("update", by)(accounts.updateAccount(name, firstname.trim, lastname.trim, email.map(_.trim)))
        )(AccountReply(400, _))
      }
    case SearchAccounts(text, replyTo) => replyTo ! search(accounts, text)
  }

  /** A Try that also catches a LinkageError (broken classpath, platform#190): it must not end the actor. */
  def attempt[T](f: => T): Try[T] = try Try(f) catch { case e: LinkageError => Failure(e) }

  private def named(username: String)(f: String => AccountReply): AccountReply =
    if (username.trim.isEmpty) AccountReply(400, InputMissing) else f(username.trim)

  private def forTenant(tenant: String, username: String)(f: (String, String) => AccountReply): AccountReply =
    validTenant(tenant).fold(AccountReply(400, InputMissing))(t => named(username)(f(t, _)))

  /** `f` answers with the Keycloak id of the account it changed, None when there was nothing to change. */
  private def change(action: String, by: String, failed: String = ChangeFailed)(f: => Option[String]): AccountReply =
    attempt(f) match {
      case Success(target) =>
        target.foreach(AccountLog.changed(action, by, _))
        AccountReply(200, "")
      case Failure(e: KeycloakClient.AccountRefused) => AccountReply(409, e.getMessage)
      case Failure(e) =>
        log.error(s"Account change $action failed", e)
        AccountReply(UpstreamFailed, failed)
    }

  private def search(accounts: KeycloakAccounts, text: String): SearchReply = {
    val nothing = AccountSearch(Nil, more = false)
    // * and " mean something to Keycloak's search and are left out there
    if (text.count(c => !c.isWhitespace && c != '*' && c != '"') < MinSearch) SearchReply(400, nothing, SearchTooShort)
    else attempt(accounts.searchAccounts(text)) match {
      case Success(found) => SearchReply(200, found)
      case Failure(e) =>
        log.error("Searching the accounts failed", e)
        SearchReply(UpstreamFailed, nothing, SearchFailed)
    }
  }
}
