package at.ourproject

import com.typesafe.config.{Config, ConfigFactory}
import org.slf4j.LoggerFactory

object KeycloakConfig {
  /** The admin-cli client of the realm (Keycloak admin API). */
  case class Admin(url: String, clientId: String, clientSecret: String, realm: String)

  /** What the token check expects: the issuer, where the keys are fetched from and the audience. */
  case class TokenCheck(issuer: String, jwksUrl: String, audience: String)

  /** The one load of the configuration, also for the actor system. */
  val config: Config = ConfigFactory.load()

  def keycloakAdminConfig: Admin = adminConfigFrom(config)

  // The admin-cli client secret has no default; fail fast when it is missing or empty.
  private[ourproject] def adminConfigFrom(c: Config): Admin = {
    val secret = if (c.hasPath("keycloak.secret")) c.getString("keycloak.secret").trim else ""
    if (secret.isEmpty) {
      val msg = "KEYCLOAK_ADMIN_CLI_SECRET is not set (keycloak.secret): the admin-cli client secret is required"
      LoggerFactory.getLogger(getClass).error(msg)
      throw new IllegalStateException(msg)
    }
    Admin(
      url = c.getString("keycloak.url"),
      clientId = c.getString("keycloak.clientId"),
      clientSecret = secret,
      realm = c.getString("keycloak.realm")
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

  def tokenCheckConfig: TokenCheck = tokenCheckFrom(config)

  private[ourproject] def tokenCheckFrom(c: Config): TokenCheck = {
    val issuer = s"${c.getString("keycloakAuthenticator.url").stripSuffix("/")}/realms/${c.getString("keycloakAuthenticator.realm")}"
    // The JWKS URL can differ from the issuer: in prod the issuer must be the public Keycloak URL (iss check), while
    // the keys are fetched inside the cluster (load balancer hairpin, ingress TLS). Without it, derived from the issuer.
    val jwksUrl =
      if (c.hasPath("keycloakAuthenticator.jwksUrl")) c.getString("keycloakAuthenticator.jwksUrl")
      else s"$issuer/protocol/openid-connect/certs"
    TokenCheck(issuer, jwksUrl, c.getString("keycloakAuthenticator.clientId"))
  }
}