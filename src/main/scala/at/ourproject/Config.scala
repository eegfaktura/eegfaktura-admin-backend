package at.ourproject

import com.typesafe.config.{Config, ConfigFactory}
import org.slf4j.LoggerFactory

object KeycloakConfig {
  case class Auth(url: String, clientId: String, clientSecret: String, realm: String)

  case class Configuration(auth: Auth)

  val config: Config = ConfigFactory.load()

  def keycloakAdminConfig: Configuration = adminConfigFrom(config)

  // The admin-cli client secret has no default; fail fast when it is missing or empty.
  private[ourproject] def adminConfigFrom(c: Config): Configuration = {
    val secret = if (c.hasPath("keycloak.secret")) c.getString("keycloak.secret").trim else ""
    if (secret.isEmpty) {
      val msg = "KEYCLOAK_ADMIN_CLI_SECRET is not set (keycloak.secret): the admin-cli client secret is required"
      LoggerFactory.getLogger(getClass).error(msg)
      throw new IllegalStateException(msg)
    }
    Configuration(
      Auth(
        url = c.getString("keycloak.url"),
        clientId = c.getString("keycloak.clientId"),
        clientSecret = secret,
        realm = c.getString("keycloak.realm")
      )
    )
  }

  def requireDatabaseCredentials(): Unit = requireDatabaseCredentials(config)

  // The database user and password have no default; fail fast when one is missing or empty.
  private[ourproject] def requireDatabaseCredentials(c: Config): Unit = {
    def value(key: String) = if (c.hasPath(key)) c.getString(key).trim else ""
    if (value("slick.pgsql.vfeeg.properties.user").isEmpty || value("slick.pgsql.vfeeg.properties.password").isEmpty) {
      val msg = "DATABASE_USER / DATABASE_PASSWORD (or DB_PASSWORD) is not set (slick.pgsql.vfeeg.properties.user/password): the database credentials are required"
      LoggerFactory.getLogger(getClass).error(msg)
      throw new IllegalStateException(msg)
    }
  }

  def keycloakJWTConfig: Configuration = Configuration(
    Auth(
      url = config.getString("keycloakAuthenticator.url"),
      clientId = config.getString("keycloakAuthenticator.clientId"),
      clientSecret = "",
      realm = config.getString("keycloakAuthenticator.realm")
    )
  )
}