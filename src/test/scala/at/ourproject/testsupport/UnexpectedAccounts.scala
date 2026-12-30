package at.ourproject.testsupport

import at.ourproject.keycloak.AccountManagement.AccountSearch
import at.ourproject.keycloak.KeycloakAccounts
import at.ourproject.keycloak.KeycloakClient.{AccountView, EnsuredAccount, User}
import org.keycloak.representations.idm.GroupRepresentation

/** Every Keycloak call fails the test; a test overrides the calls it expects. */
class UnexpectedAccounts extends KeycloakAccounts {
  private def unexpected = throw new AssertionError("no Keycloak call expected")

  override def getGroups: List[GroupRepresentation] = unexpected
  override def ensureAccount(tenant: String, user: User, userGroups: List[GroupRepresentation]): EnsuredAccount = unexpected
  override def listAccounts(tenant: String): List[AccountView] = unexpected
  override def resendPasswordMail(tenant: String, username: String): String = unexpected
  override def removeTenant(tenant: String, username: String): Option[String] = unexpected
  override def setLocked(username: String, locked: Boolean): Option[String] = unexpected
  override def updateAccount(username: String, firstname: String, lastname: String, email: Option[String]): Option[String] = unexpected
  override def searchAccounts(text: String): AccountSearch = unexpected
}
