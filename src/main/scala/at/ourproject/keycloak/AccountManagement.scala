package at.ourproject.keycloak

import at.ourproject.keycloak.AccountManagement._
import at.ourproject.keycloak.KeycloakClient.{AccountRefused, AccountUnknown, AccountView, hasTenant, tenantsOf}
import org.keycloak.admin.client.resource.{UserResource, UsersResource}
import org.keycloak.representations.idm.UserRepresentation
import org.slf4j.Logger

import scala.util.control.NonFatal

/**
 * Changes to existing accounts (platform#326). Every change reads the account first, so that groups, the pending
 * password action and other attributes survive, and is refused for a protected account; when its roles cannot be read,
 * the Keycloak error is thrown and nothing is changed.
 */
trait AccountManagement extends KeycloakAccounts {
  import scala.jdk.CollectionConverters._

  protected def users: UsersResource
  protected def log: Logger

  def removeTenant(tenant: String, username: String): Option[String] = change(username) { (account, user) =>
    val values = KeycloakClient.tenantValues(user)
    if (hasTenant(values, tenant)) {
      val rest = withoutTenant(values, tenant)
      if (rest.isEmpty) user.getAttributes.remove("tenant")
      else user.getAttributes.put("tenant", new java.util.ArrayList[String](rest.asJava))
      account.update(user)
      true
    } else false
  }

  def setLocked(username: String, locked: Boolean): Option[String] = change(username) { (account, user) =>
    if (user.isEnabled == locked) {
      user.setEnabled(!locked)
      account.update(user)
      // Keycloak already refuses a disabled account; this keeps its old sessions from working again once it is unlocked
      if (locked) try account.logout() catch {
        case e @ (NonFatal(_) | _: LinkageError) => log.warn("Could not end the sessions of a locked account", e)
      }
      true
    } else false
  }

  def updateAccount(username: String, firstname: String, lastname: String, email: String): Option[String] =
    change(username) { (account, user) =>
      val sameEmail = Option(user.getEmail).exists(_.equalsIgnoreCase(email))
      if (sameEmail && user.getFirstName == firstname && user.getLastName == lastname) false
      else {
        user.setFirstName(firstname)
        user.setLastName(lastname)
        if (!sameEmail) {
          user.setEmail(email)
          // the operator vouches for the address, as for a new account
          user.setEmailVerified(true)
        }
        try account.update(user) catch {
          case e: jakarta.ws.rs.ClientErrorException if e.getResponse.getStatus == 409 => throw new AccountRefused(EmailInUse)
          case _: jakarta.ws.rs.BadRequestException => throw new AccountRefused(DataRefused)
        }
        true
      }
    }

  def searchAccounts(text: String): AccountSearch = {
    // Keycloak looks for each word at the start of username, e-mail and names; with * anywhere in them
    val words = text.split("[\\s*\"]+").filter(_.nonEmpty).map(w => s"*$w*").mkString(" ")
    val found = users.search(words, Integer.valueOf(0), Integer.valueOf(MaxFound + 1), java.lang.Boolean.FALSE).asScala.toList
    AccountSearch(accountViews(found.take(MaxFound)), more = found.size > MaxFound)
  }

  protected def accountViews(found: List[UserRepresentation]): List[AccountView] =
    found.map { u =>
      AccountView(
        username = u.getUsername,
        firstname = Option(u.getFirstName).getOrElse(""),
        lastname = Option(u.getLastName).getOrElse(""),
        email = Option(u.getEmail).getOrElse(""),
        enabled = u.isEnabled,
        passwordPending = KeycloakClient.passwordPending(u),
        tenants = tenantsOf(KeycloakClient.tenantValues(u)).sorted,
        `protected` = shownAsProtected(u))
    }.sortBy(a => (a.lastname.toLowerCase, a.firstname.toLowerCase))

  /** The account with exactly this username. */
  protected def accountOf(username: String): UserResource =
    users.searchByUsername(username, true).asScala.headOption.map(u => users.get(u.getId))
      .getOrElse(throw new AccountRefused(AccountUnknown))

  /** Runs `f`, which says whether it changed the account; the Keycloak id of a changed account. */
  private def change(username: String)(f: (UserResource, UserRepresentation) => Boolean): Option[String] =
    try {
      val account = accountOf(username)
      val user = account.toRepresentation
      if (isProtected(user)) throw new AccountRefused(ProtectedAccount)
      if (f(account, user)) Some(user.getId) else None
    } catch {
      // as RuntimeException: a LinkageError (platform#190) would leave the Try of the service
      case e: LinkageError => throw new RuntimeException(e)
    }

  /** Support accounts (also with the role from a group) and the technical accounts of Keycloak clients. */
  private def isProtected(user: UserRepresentation): Boolean =
    user.getUsername.startsWith(ServiceAccountPrefix) ||
      users.get(user.getId).roles().realmLevel().listEffective().asScala.exists(_.getName == SuperuserRole)

  /** For the lists: an account whose roles cannot be read cannot be changed either. */
  private def shownAsProtected(user: UserRepresentation): Boolean =
    try isProtected(user) catch {
      case e @ (NonFatal(_) | _: LinkageError) =>
        log.warn("Could not read the roles of an account, shown as protected", e)
        true
    }
}

object AccountManagement {
  /** more: there are further accounts, the operator has to search more precisely. */
  case class AccountSearch(accounts: List[AccountView], more: Boolean)

  /** The most accounts a search answers with. */
  val MaxFound = 50

  val SuperuserRole = "superuser"
  private val ServiceAccountPrefix = "service-account-"

  val ProtectedAccount = "Das ist ein Support-Account oder ein technischer Account. Er kann nur in Keycloak geändert werden."
  val EmailInUse = "Es gibt schon einen anderen Account mit dieser E-Mail-Adresse."
  val DataRefused = "Keycloak nimmt diese Angaben nicht an. Bitte Name und E-Mail-Adresse prüfen."

  /** The attribute values without the tenant, in the form they are stored in; case-insensitive, exact. */
  def withoutTenant(values: List[String], tenant: String): List[String] = values.flatMap { value =>
    if (!hasTenant(List(value), tenant)) Some(value)
    else Some(tenantsOf(List(value)).filterNot(_.equalsIgnoreCase(tenant))).filter(_.nonEmpty).map(KeycloakClient.tenantAttribute)
  }
}
