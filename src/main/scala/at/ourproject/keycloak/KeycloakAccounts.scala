package at.ourproject.keycloak

import at.ourproject.keycloak.AccountManagement.AccountSearch
import at.ourproject.keycloak.KeycloakClient.{AccountView, EnsuredAccount, User}
import org.keycloak.representations.idm.GroupRepresentation

/** The accounts side of Keycloak the registration needs; [[KeycloakClient]] is the implementation, tests give a fake. */
trait KeycloakAccounts {

  def getGroups: List[GroupRepresentation]

  /** Give a person access to the community: a new account or, if the e-mail is known, the existing one. */
  def ensureAccount(tenant: String, user: User, userGroups: List[GroupRepresentation]): EnsuredAccount

  /** The accounts with access to the community. */
  def listAccounts(tenant: String): List[AccountView]

  /** Send the mail to set the password again; refused (AccountRefused) unless the account still has to set it. Answers with the Keycloak id. */
  def resendPasswordMail(tenant: String, username: String): String

  // The changes answer with the Keycloak id of the account, None when there was nothing to change; a protected account
  // is refused (AccountRefused).

  /** Take the community from the account; the account and its other communities stay. */
  def removeTenant(tenant: String, username: String): Option[String]

  /** Lock (and end the sessions of) or unlock the whole account. */
  def setLocked(username: String, locked: Boolean): Option[String]

  /** Change names and, if given, the e-mail; the username stays. */
  def updateAccount(username: String, firstname: String, lastname: String, email: Option[String]): Option[String]

  /** The accounts of all communities with each word of the text in username, names or e-mail. */
  def searchAccounts(text: String): AccountSearch
}
