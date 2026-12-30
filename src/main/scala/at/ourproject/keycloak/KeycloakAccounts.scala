package at.ourproject.keycloak

import at.ourproject.keycloak.KeycloakClient.{AccountView, User}
import org.keycloak.representations.idm.GroupRepresentation

/** The accounts side of Keycloak the registration needs; [[KeycloakClient]] is the implementation, tests give a fake. */
trait KeycloakAccounts {

  def getGroups: List[GroupRepresentation]

  /** Give a person access to the community: a new account or, if the e-mail is known, the existing one. */
  def ensureAccount(tenant: String, user: User, userGroups: List[GroupRepresentation]): AccountStatus.Value

  /** The accounts with access to the community. */
  def listAccounts(tenant: String): List[AccountView]

  /** Send the mail to set the password again; refused (AccountRefused) unless the account still has to set it. */
  def resendPasswordMail(tenant: String, username: String): Unit
}
