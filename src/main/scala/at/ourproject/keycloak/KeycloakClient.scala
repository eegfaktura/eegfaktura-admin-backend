package at.ourproject.keycloak

import at.ourproject.KeycloakConfig.Admin
import at.ourproject.keycloak.KeycloakClient.{AccountRefused, AccountView, EnsuredAccount, User, hasTenant, tenantValues}
import org.keycloak.OAuth2Constants
import org.keycloak.admin.client.resource.{RealmResource, UserResource, UsersResource}
import org.keycloak.admin.client.{CreatedResponseUtil, Keycloak, KeycloakBuilder}
import org.keycloak.representations.idm.{CredentialRepresentation, GroupRepresentation, UserRepresentation}
import org.slf4j.{Logger, LoggerFactory}

import java.util.Locale
import scala.util.control.NonFatal

class KeycloakClient(keycloakAdminClient: Keycloak, realmName: String) extends AccountManagement {
  protected def realm: RealmResource = keycloakAdminClient.realm(realmName)
  protected def users: UsersResource = realm.users()

  import scala.jdk.CollectionConverters._

  val log: Logger = LoggerFactory.getLogger(getClass)

  /** Users with exactly this e-mail; a Keycloak error is thrown, not read as "no user". */
  protected def searchUsersByEmail(email: String): java.util.List[UserRepresentation] =
    users.searchByEmail(email, true)

  /** The id of the user with this e-mail, None if there is none; a Keycloak error is thrown, not read as "no user". */
  def findUserId(email: String): Option[String] = searchUsersByEmail(email).asScala.headOption.map(_.getId)

  def normalizeName(name: String): String = {
    val replacements = Map (
    "ü" -> "ue",
    "ä" -> "ae",
    "ö" -> "oe",
    "ß" -> "ss"
    )

    replacements.foldLeft (name) {
    case (str, (char, replacement) ) => str.replace (char, replacement)
    }
  }

  /** Up to 6 characters of the normalised last name plus up to 2 of the first name. */
  def buildUsername(firstname: String, lastname: String): String =
    s"${normalizeName(lastname).take(6)}${firstname.take(2)}"

  /** Username for an existing user without one: first name plus up to 2 characters of the last name. */
  def fallbackUsername(firstname: String, lastname: String): String =
    s"$firstname${lastname.take(2)}"

  /** The new account's id, and whether the mail to set the password failed. */
  def createUser(user: User, tenant: String, userGroups: List[GroupRepresentation]): (String, Boolean) = {
    log.info(s"Create Keycloak-User for tenant ${tenant.toUpperCase(Locale.ROOT)}")

    try {
      val userRepresentation = new UserRepresentation()
      userRepresentation.setEnabled(true)
      userRepresentation.setEmailVerified(true)
      userRepresentation.setFirstName(user.firstName)
      userRepresentation.setLastName(user.lastName)
      userRepresentation.setEmail(user.email)
      userRepresentation.setAttributes(Map("tenant" -> List(KeycloakClient.tenantAttribute(List(tenant.toUpperCase(Locale.ROOT)))).asJava).asJava)

      // with the account in one call: an account with the community but without the groups would be refused as one
      // with less rights when the operator tries again
      userRepresentation.setGroups(userGroups.map(_.getPath).asJava)

      // The e-mail is checked before; a conflict here is a username another person already has
      // (same name prefix): try the next candidate. A username given by the operator is used as it is.
      val candidates = user.username match {
        case Some(given) => List(given)
        case None => KeycloakClient.usernameCandidates(buildUsername(user.firstName, user.lastName))
      }
      def create(rest: List[String]): jakarta.ws.rs.core.Response = {
        userRepresentation.setUsername(rest.head)
        val response = users.create(userRepresentation)
        if (response.getStatus == 409 && rest.tail.nonEmpty) {
          response.close()
          create(rest.tail)
        } else response
      }
      val response = create(candidates)
      if (response.getStatus == 409 && user.username.isEmpty) {
        response.close()
        // 409 also means "e-mail taken": another request may have created the account since the check
        throw new AccountRefused(
          if (findUserId(user.email).isDefined) KeycloakClient.EmailTaken else KeycloakClient.NoFreeUsername)
      }
      log.info(s"CREATE USER RESPONSE: ${response.getStatus}")
      val userId = CreatedResponseUtil.getCreatedId(response)

      // No fixed fallback password: without a password from the request the
      // user gets a random one and a mail to set their own.
      val givenPassword = user.password.filter(_.nonEmpty)

      log.info("Apply Password Credentials ...")
      val userResource = users.get(userId)
      addCredentials(userResource, givenPassword.getOrElse(KeycloakClient.randomPassword()))
      val mailFailed = givenPassword.isEmpty && !sendUpdatePasswordMail(userResource)

      (userId, mailFailed)
    } catch {
      case e: AccountRefused => throw e
      case e: Exception => throw new RuntimeException(s"Cannot create User: ${e.getMessage}", e)
    }
  }

  /**
   * Add appropriate tenant configuration to the user representation.
   *
   * @param user User representation which will be changed
   * @param tenant       Tenant to be added
   */
  private def withTenantAttribute(user: UserRepresentation, tenant: String): UserRepresentation = {
    // keep the other attributes and the tenants the user already has, whatever form they are stored in
    val attributes = Option(user.getAttributes).getOrElse(new java.util.HashMap[String, java.util.List[String]]())
    attributes.put("tenant", new java.util.ArrayList[String](KeycloakClient.withTenant(tenantValues(user), tenant).asJava))
    user.setAttributes(attributes)
    user
  }

  /**
   * Configure existing user to be a valid eegfaktura user.
   *
   * @param userId Keycloak UserId to be configured
   * @param tenant User should be part of the tenant
   * @param userInfo The person; only the names are used, for an account without them
   * @param userGroups Expected User Groups to be assigned
   * @return the linked account: whether it is locked, and whether a mail to set the password was needed and failed
   */
  def configureUser(userId: String, tenant: String, userInfo: User, userGroups: List[GroupRepresentation]): EnsuredAccount = {
    try {
      // users.get never answers null: an unknown id fails at toRepresentation
      val userResource = users.get(userId)
      val user = userResource.toRepresentation

      log.info(s"Configure Keycloak-User for tenant ${tenant.toUpperCase(Locale.ROOT)}")

      // Users can change their own e-mail: an account with an unconfirmed address could have taken the address of
      // the person meant here and would get the community. Only a confirmed address is linked (platform#166).
      if (!Option(user.isEmailVerified).exists(_.booleanValue()))
        throw new AccountRefused(KeycloakClient.EmailNotVerified)

      // The groups hold for all communities of the account: an account that already has a community but not
      // EEG_ADMIN would silently become admin there too (e.g. a member login). Decided 21.10.2026: refuse. Other
      // groups are added (EEG_OWNER grants nothing today).
      val current = userResource.groups().asScala.map(_.getName).toSet
      val existingTenants = KeycloakClient.tenantsOf(tenantValues(user))
      if (existingTenants.nonEmpty && userGroups.exists(g => KeycloakClient.RightsGroups.contains(g.getName) && !current.contains(g.getName)))
        throw new AccountRefused(KeycloakClient.LessRights)

      def missing(value: String): Boolean = value == null || value.isEmpty

      if (missing(user.getFirstName)) {
        user.setFirstName(userInfo.firstName)
        log.debug("Update User Firstname")
      }

      if (missing(user.getLastName)) {
        user.setLastName(userInfo.lastName)
        log.debug("Update User Lastname")
      }

      if (missing(user.getUsername)) {
        user.setUsername(fallbackUsername(userInfo.firstName, userInfo.lastName))
        log.debug("Update User Username")
      }

      // The community comes last: when a step before fails, the account has got no access and the operator can try again.
      val groups = userResource.groups()
      userGroups.foreach(g => if (!groups.contains(g)) userResource.joinGroup(g.getId))

      // Only a user without any credential gets one: a random temporary
      // password plus a mail to set their own. If the credentials cannot be
      // read, nothing is changed — an existing password must never be replaced.
      val withoutCredentials = try userResource.credentials().asScala.isEmpty catch {
        case e @ (NonFatal(_) | _: LinkageError) =>
          log.warn("Could not read the credentials of the user, left unchanged", e)
          false
      }
      if (withoutCredentials) {
        addCredentials(userResource = userResource, password = KeycloakClient.randomPassword())
        // the update below would drop the required action UPDATE_PASSWORD that this adds
        user.setRequiredActions(userResource.toRepresentation.getRequiredActions)
      }

      userResource.update(withTenantAttribute(user, tenant.toUpperCase(Locale.ROOT)))

      EnsuredAccount(AccountStatus.linked, userId, locked = !user.isEnabled,
        mailFailed = withoutCredentials && !sendUpdatePasswordMail(userResource))
    } catch {
      case e: IllegalStateException => throw e
      case e @ (NonFatal(_) | _: LinkageError) =>
        log.error("Configuring the Keycloak user failed", e)
        throw new RuntimeException(s"Cannot configure user: ${e.getMessage}", e)
    }
  }

  /**
   * Give a person access to a community: a new account (random temporary password and a mail to set
   * their own, unless the user brings a password) or, if the e-mail is known, the existing account gets the community
   * and the groups.
   */
  def ensureAccount(tenant: String, user: User, userGroups: List[GroupRepresentation]): EnsuredAccount =
    findUserId(user.email) match {
      case Some(id) =>
        configureUser(id, tenant, user, userGroups)
      case None =>
        val (id, mailFailed) = createUser(user, tenant, userGroups)
        EnsuredAccount(AccountStatus.created, id, mailFailed)
    }

  /** Accounts with access to the community. Keycloak cannot search the JSON list in the attribute: all users are read page by page. */
  def listAccounts(tenant: String): List[AccountView] = {
    val all = users
    val pageSize = 100

    def page(first: Int): List[UserRepresentation] = {
      val chunk = all.list(first, pageSize).asScala.toList
      if (chunk.size < pageSize) chunk else chunk ++ page(first + pageSize)
    }

    accountViews(page(0).filter(u => hasTenant(tenantValues(u), tenant)))
  }

  /**
   * Mail the person a new link to set their password (platform#325). Only for an account of the community that is
   * enabled and still has to set it; a failure to send is thrown, the operator sees it.
   */
  def resendPasswordMail(tenant: String, username: String): String = {
    val userResource = accountOf(username)
    val user = userResource.toRepresentation
    if (!hasTenant(tenantValues(user), tenant)) throw new AccountRefused(KeycloakClient.AccountUnknown)
    if (!user.isEnabled) throw new AccountRefused(KeycloakClient.AccountDisabled)
    if (!KeycloakClient.passwordPending(user)) throw new AccountRefused(KeycloakClient.PasswordSet)
    if (Option(user.getEmail).forall(_.trim.isEmpty)) throw new AccountRefused(KeycloakClient.NoEmail)
    executePasswordMail(userResource)
    user.getId
  }

  private def executePasswordMail(userResource: UserResource): Unit =
    userResource.executeActionsEmail(List(KeycloakClient.UpdatePassword).asJava, Integer.valueOf(KeycloakClient.PasswordLinkSeconds))

  /**
   * Ask Keycloak to mail the user a link to set their own password. A failure
   * (e.g. no SMTP in the realm) is logged and answered with false: the
   * account exists, the operator can send the mail again.
   */
  private def sendUpdatePasswordMail(userResource: UserResource): Boolean = {
    try {
      executePasswordMail(userResource)
      true
    } catch {
      case e @ (NonFatal(_) | _: LinkageError) =>
        log.warn("Could not send the set-password mail to the user", e)
        false
    }
  }

  /**
   * Add a temporary password credential to the user resource
   *
   * @param userResource User resource to be changed
   * @param password Temporal password for the specified user
   */
  private def addCredentials(userResource: UserResource, password: String): Unit = {
    // Set password for User
    val passwordCred = new CredentialRepresentation()
    passwordCred.setTemporary(true)
    passwordCred.setType(CredentialRepresentation.PASSWORD)
    passwordCred.setValue(password)

    // Set password credential
    userResource.resetPassword(passwordCred)
  }

  def getGroups: List[GroupRepresentation] = {
    try {
      realm.groups().groups().asScala.toList
    } catch {
      case e @ (NonFatal(_) | _: LinkageError) => throw new RuntimeException(e)
    }
  }
}


object AccountStatus extends Enumeration {
  val created, linked, failed = Value
}

object KeycloakClient {
  case class User(username: Option[String], firstName: String, lastName: String, email: String, password: Option[String])

  /**
   * What the admin tool shows of an account: no id. tenants: all communities of the account; protected: a support or
   * technical account, which cannot be changed here.
   */
  case class AccountView(username: String, firstname: String, lastname: String, email: String, enabled: Boolean,
                         passwordPending: Boolean, tenants: List[String] = Nil, `protected`: Boolean = false)

  /** mailFailed: the person needs the mail to set their password, but it could not be sent; locked: an existing account that is locked. */
  case class EnsuredAccount(status: AccountStatus.Value, userId: String, mailFailed: Boolean = false, locked: Boolean = false)

  val EmailNotVerified = "Es gibt schon einen Account mit dieser E-Mail-Adresse, die Adresse ist dort aber nicht bestätigt. Bitte in Keycloak prüfen."

  val LessRights = "Es gibt schon einen Account mit dieser E-Mail-Adresse, er hat bisher weniger Rechte. Die Rechte gelten für alle seine EEGs: bitte in Keycloak klären."

  val EmailTaken = "Für diese E-Mail-Adresse wurde gerade ein Account angelegt. Bitte noch einmal versuchen."

  val NoFreeUsername = "Für diesen Namen ist kein Benutzername mehr frei. Bitte den Account in Keycloak anlegen."

  val AccountUnknown = "Es gibt keinen Account mit diesem Benutzernamen in dieser EEG."

  val AccountDisabled = "Der Account ist gesperrt."

  val NoEmail = "Der Account hat keine E-Mail-Adresse. Bitte über „Ändern“ ergänzen."

  val PasswordSet = "Das Passwort ist schon gesetzt. Die Person kann „Passwort vergessen?“ auf der Anmeldeseite verwenden."

  /** How long the link in the set-password mail is valid: 3 days instead of the realm's default (platform#325). */
  val PasswordLinkSeconds: Int = 3 * 24 * 60 * 60

  private val UpdatePassword = "UPDATE_PASSWORD"

  /** Does the person still have to set their password? */
  private[keycloak] def passwordPending(user: UserRepresentation): Boolean =
    Option(user.getRequiredActions).exists(_.contains(UpdatePassword))

  /** The values of the tenant attribute, none if there is none. */
  private[keycloak] def tenantValues(user: UserRepresentation): List[String] = {
    import scala.jdk.CollectionConverters._
    Option(user.getAttributes).flatMap(a => Option(a.get("tenant"))).map(_.asScala.toList).getOrElse(Nil)
  }

  /** The groups that grant rights; an existing account is not raised to them (platform#166). */
  val RightsGroups: Set[String] = Set("EEG_ADMIN")

  /** An expected refusal (not a Keycloak fault): the operator has to clear it in Keycloak. */
  final class AccountRefused(message: String) extends IllegalStateException(message)

  /** The tenant attribute: a JSON list as text. */
  def tenantAttribute(tenants: List[String]): String = {
    import io.circe.syntax._
    tenants.asJson.noSpaces
  }

  /** The username, then the username with 2 … 99 appended. */
  def usernameCandidates(base: String): List[String] = base :: (2 to 99).map(i => s"$base$i").toList

  private def jsonList(value: String): Option[List[String]] = io.circe.parser.decode[List[String]](value).toOption
  private def jsonString(value: String): Option[String] = io.circe.parser.decode[String](value).toOption

  /**
   * The tenants in the attribute values. The token mapper reads every value as JSON, and both forms occur: one
   * value with a list (`["RC100001","GC100002-001"]`, as this service writes it) or one value per tenant
   * (`"RC100001"`, e.g. set in the Keycloak console or the realm import); a plain value is taken as it is (the
   * token mapper cannot read it, a tenant added to such values is written as JSON string).
   */
  def tenantsOf(values: List[String]): List[String] =
    values.flatMap(v => jsonList(v).orElse(jsonString(v).map(List(_))).getOrElse(List(v.trim))).filter(_.nonEmpty)

  /** Do the attribute values contain the tenant? Case-insensitive. */
  def hasTenant(values: List[String], tenant: String): Boolean = tenantsOf(values).exists(_.equalsIgnoreCase(tenant))

  /** The attribute values with the tenant added, in the form they already have; unchanged if it is there. */
  def withTenant(values: List[String], tenant: String): List[String] =
    if (hasTenant(values, tenant)) values
    else if (values.isEmpty || values.exists(v => jsonList(v).isDefined)) List(tenantAttribute(tenantsOf(values) :+ tenant))
    else values :+ io.circe.Json.fromString(tenant).noSpaces

  private val secureRandom = new java.security.SecureRandom()

  /** Random temporary password; one character of each class for common realm password policies. */
  def randomPassword(): String = {
    val bytes = new Array[Byte](24)
    secureRandom.nextBytes(bytes)
    "Aa1!" + java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)
  }

  def apply(config: Admin): KeycloakClient = {
    val keycloakAdminClient = KeycloakBuilder.builder()
      .serverUrl(config.url)
      .realm(config.realm)
      .clientId(config.clientId)
      .clientSecret(config.clientSecret)
      .grantType(OAuth2Constants.CLIENT_CREDENTIALS)
      .build()
    new KeycloakClient(keycloakAdminClient, config.realm)
  }
}
