package at.ourproject.services

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, SupervisorStrategy}
import org.apache.pekko.grpc.GrpcClientSettings
import at.energydash.admin.{RegisterPontonRequest, RegisterPontonServiceClient}
import at.ourproject.admin.{AdminEegServiceClient, UpdateEegRequest}
import at.ourproject.keycloak.{AccountStatus, KeycloakAccounts, KeycloakClient}
import at.ourproject.keycloak.KeycloakClient.{AccountView, User}
import at.ourproject.logging.LogContext
import at.ourproject.register.{RegisterEegRequest, RegisterEegServiceClient}
import io.circe.{Decoder, Encoder}
import org.slf4j.{Logger, LoggerFactory}

import java.util.Locale
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

object GridAreaType extends Enumeration {
  type GridArea = Value

  implicit val decoder: Decoder[Value] = Decoder.decodeEnumeration(this)
  implicit val encoder: Encoder[Value] = Encoder.encodeEnumeration(this)

  val LOCAL, REGIONAL, GEA, BEG, P2P, EVA = Value
}

object GridAllocationType extends Enumeration {
  type GridAllocation = Value

  implicit val decoder: Decoder[Value] = Decoder.decodeEnumeration(this)
  implicit val encoder: Encoder[Value] = Encoder.encodeEnumeration(this)

  val DYNAMIC, STATIC = Value
}

object EegLegalType extends Enumeration {
  type EegLegal = Value

  implicit val decoder: Decoder[Value] = Decoder.decodeEnumeration(this)
  implicit val encoder: Encoder[Value] = Encoder.encodeEnumeration(this)

  val verein, genossenschaft, gesellschaft, keine = Value
}

object PontonCommType extends Enumeration {
  type PontonComm = Value

  implicit val decoder: Decoder[Value] = Decoder.decodeEnumeration(this)
  implicit val encoder: Encoder[Value] = Encoder.encodeEnumeration(this)

  val NONE, KEP, MAIL = Value
}

object RegisterService {

  import at.ourproject.services.EegLegalType.EegLegal
  import at.ourproject.dao.SettlementIntervalType
  import at.ourproject.dao.SettlementIntervalType.SettlementIntervalType
  import at.ourproject.services.GridAllocationType.GridAllocation
  import at.ourproject.services.GridAreaType.GridArea
  import at.ourproject.services.PontonCommType.PontonComm

  trait Command extends LogContext.Carrier

  trait ResponseCommand extends Command

  /** host and port, which eegfaktura-admin still sends, are not read: Ponton is reached through eda-xp. */
  case class PontonInfo(username: String, password: String, domain: String, pontonCommType: PontonComm)

  case class PontonRegInfo(tenant: String, rcNumber: String, pontonInfo: PontonInfo)

  case class Contact(street: String, streetNumber: String, city: String, zip: String, web: Option[String], phone: Option[String])

  case class AccountInfo(iban: String, owner: String, sepa: Boolean)

  case class BusinessInfo(legal: EegLegal, settlementInterval: SettlementIntervalType)

  case class Grid(id: String, name: String, area: GridArea, allocation: GridAllocation)

  case class UserInfo(username: String, password: String, firstname: String, lastname: String, email: String)

  /** A person with access to a community; all accounts have the same rights. */
  case class AccountUser(firstname: String, lastname: String, email: String)

  /** status: created, linked (existing account got the community) or failed (message says why). */
  case class AccountResult(email: String, status: String, message: String)

  case class Eeg(tenant: String, rcNumber: String, communityId: String, name: String, description: String, online: Boolean,
                 accountInfo: AccountInfo, businessInfo: BusinessInfo, grid: Grid, contact: Contact, pontonInfo: PontonInfo, user: UserInfo,
                 accounts: Option[List[AccountUser]] = None)

  case class RegisterEeg(eeg: Eeg, replyTo: ActorRef[Command]) extends Command

  /** accounts: the result per login: per account of the registration's list, without a list the contact's. */
  case class EegRegistered(code: Int, message: String, accounts: List[AccountResult] = Nil) extends ResponseCommand
  case class EegRegisterError(code: Int, message: String) extends ResponseCommand

  case class AddAccount(tenant: String, user: AccountUser, replyTo: ActorRef[Command]) extends Command
  case class AddAccountResponse(status: Int, result: AccountResult) extends Command

  case class ListAccounts(tenant: String, replyTo: ActorRef[Command]) extends Command
  case class ListAccountsResponse(status: Int, accounts: List[AccountView], message: String = "") extends Command

  case class PasswordMail(username: String)

  case class ResendPasswordMail(tenant: String, username: String, replyTo: ActorRef[Command]) extends Command
  case class PasswordMailResponse(code: Int, message: String) extends Command

  case class PontonRegister(tenant: String, rcNumber: String, pontonInfo: PontonInfo, replyTo: ActorRef[Command]) extends Command
  case class PontonRegisterResponse(status: Int, message: String) extends Command

  val log: Logger = LoggerFactory.getLogger(getClass)

  /** Ponton is registered with KEP only; the mail transport is no longer used. */
  val KepCommType: String = PontonCommType.KEP.toString
  val MailNotSupported: String = "MAIL-Transport wird nicht mehr unterstützt"
  val NoPontonSelected: String = "Keine Ponton-Anbindung gewählt"

  /** RegisteredEegReply.status of the backend: the tenant exists, nothing was written (261015-ca1). */
  val EegExistsStatus: Int = 409

  /** The backend or eda-xp refused the step or could not be called (HTTP 502 Bad Gateway). */
  val UpstreamFailed: Int = 502
  def eegAlreadyRegistered(tenant: String, rcNumber: String): String =
    s"EEG ist bereits registriert (Tenant ${tenant.toUpperCase(Locale.ROOT)}, RC-Nummer ${rcNumber.toUpperCase(Locale.ROOT)}). Es wurde nichts geändert; fehlende Logins oder Ponton über „EEG Accounts“ bzw. „Ponton Verbindung“ ergänzen."

  /** New communities are registered with dynamic allocation only (E6, platform#229); existing ones keep theirs. */
  val StaticAllocationRefused: String = "Neue Gemeinschaften können nur mit dynamischer Aufteilung registriert werden."

  val PasswordMailFailed: String = "Die Mail konnte nicht gesendet werden. Bitte später noch einmal versuchen."

  /** The gRPC value of each community type, without a default (never REGIONAL for an unknown type). */
  val GrpcGridArea: Map[GridArea, RegisterEegRequest.GRID_AREA] = Map(
    GridAreaType.LOCAL -> RegisterEegRequest.GRID_AREA.LOCAL,
    GridAreaType.REGIONAL -> RegisterEegRequest.GRID_AREA.REGIONAL,
    GridAreaType.BEG -> RegisterEegRequest.GRID_AREA.BEG,
    GridAreaType.GEA -> RegisterEegRequest.GRID_AREA.GEA,
    GridAreaType.P2P -> RegisterEegRequest.GRID_AREA.P2P,
    GridAreaType.EVA -> RegisterEegRequest.GRID_AREA.EVA)

  /** The gRPC value of each legal form. */
  val GrpcLegal: Map[EegLegal, RegisterEegRequest.EEG_LEGAL] = Map(
    EegLegalType.verein -> RegisterEegRequest.EEG_LEGAL.verein,
    EegLegalType.gesellschaft -> RegisterEegRequest.EEG_LEGAL.gesellschaft,
    EegLegalType.genossenschaft -> RegisterEegRequest.EEG_LEGAL.genossenschaft,
    EegLegalType.keine -> RegisterEegRequest.EEG_LEGAL.keine)

  /** The gRPC value of each settlement interval. */
  val GrpcSettlement: Map[SettlementIntervalType, RegisterEegRequest.EEG_SETTELMENT] = Map(
    SettlementIntervalType.ANNUAL -> RegisterEegRequest.EEG_SETTELMENT.ANNUAL,
    SettlementIntervalType.BIANNUAL -> RegisterEegRequest.EEG_SETTELMENT.BIANNUAL,
    SettlementIntervalType.QUARTER -> RegisterEegRequest.EEG_SETTELMENT.QUARTER,
    SettlementIntervalType.MONTHLY -> RegisterEegRequest.EEG_SETTELMENT.MONTHLY)

  /** Groups of every account of a community: all accounts have the same rights (platform#166). */
  val AccountGroups: List[String] = List("EEG_ADMIN", "EEG_OWNER")

  private val FailedStatus: String = AccountStatus.failed.toString

  private val EmailPattern = "^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$".r

  private val TenantPattern = "^[A-Za-z0-9_-]+$".r

  /** A tenant as it goes into the Keycloak attribute: trimmed, only letters, digits, _ and -. */
  def validTenant(tenant: String): Option[String] = Option(tenant).map(_.trim).filter(t => TenantPattern.findFirstIn(t).isDefined)

  /** Why the account cannot be created, if it cannot. */
  def invalidAccount(user: AccountUser): Option[String] =
    if (user.firstname.trim.isEmpty || user.lastname.trim.isEmpty) Some("Vorname und Nachname erforderlich")
    else if (EmailPattern.findFirstIn(user.email.trim).isEmpty) Some("E-Mail-Adresse ungültig")
    else None

  /** A login for the account: Keycloak picks the username, the person gets a random password and a mail. */
  def login(user: AccountUser): User = User(None, user.firstname, user.lastname, user.email, None)

  /** Set up the logins; a failure becomes a result, not an exception. The groups are read once. */
  def setupAccounts(accounts: KeycloakAccounts, tenant: String, users: List[User]): List[AccountResult] = {
    lazy val userGroups = accountGroups(accounts)
    users.map(user => setupAccount(accounts, tenant, user, userGroups).result)
  }

  private def accountGroups(accounts: KeycloakAccounts) =
    accounts.getGroups.filter(g => AccountGroups.contains(g.getName))

  /** The result of one login; refused: Keycloak refused it on purpose (the operator has to clear it there). */
  private case class Outcome(result: AccountResult, refused: Boolean = false)

  private def setupAccount(accounts: KeycloakAccounts, tenant: String, user: User,
                           userGroups: => List[org.keycloak.representations.idm.GroupRepresentation]): Outcome =
    invalidAccount(AccountUser(user.firstName, user.lastName, user.email)) match {
      case Some(reason) => Outcome(AccountResult(user.email, FailedStatus, reason))
      case None =>
        val u = user.copy(firstName = user.firstName.trim, lastName = user.lastName.trim, email = user.email.trim)
        Try(accounts.ensureAccount(tenant, u, userGroups)) match {
          case Success(status) => Outcome(AccountResult(u.email, status.toString, ""))
          case Failure(e) =>
            log.error(s"Setting up an account for tenant ${tenant.toUpperCase(Locale.ROOT)} failed", e)
            Outcome(AccountResult(u.email, FailedStatus, e.getMessage), refused = e.isInstanceOf[KeycloakClient.AccountRefused])
        }
    }

  /**
   * The logins of a registration: the listed accounts without duplicates (e-mail, case-insensitive); without a list
   * the contact, with the username and password the operator gave (eegfaktura-admin relies on it).
   */
  def registrationLogins(eeg: Eeg): List[User] =
    eeg.accounts.filter(_.nonEmpty) match {
      case Some(accounts) =>
        accounts.foldLeft(List.empty[AccountUser])((acc, a) =>
          if (acc.exists(_.email.trim.equalsIgnoreCase(a.email.trim))) acc else acc :+ a).map(login)
      case None =>
        List(User(Option(eeg.user.username).filter(_.nonEmpty), eeg.user.firstname, eeg.user.lastname, eeg.user.email,
          Option(eeg.user.password).filter(_.nonEmpty)))
    }

  private def pontonRequest(rcNumber: String, info: PontonInfo, commType: String): RegisterPontonRequest =
    RegisterPontonRequest(rcNumber.toUpperCase(Locale.ROOT), info.username, info.password, info.domain, commType)

  /** Registers an online community with a Ponton connection at eda-xp; true when there is nothing to register. */
  def registerPonton(eeg: Eeg, pontonClient: RegisterPontonServiceClient)(implicit ec: ExecutionContext): Future[Boolean] =
    if (eeg.online && eeg.pontonInfo.pontonCommType != PontonCommType.NONE)
      pontonClient.register(pontonRequest(eeg.rcNumber, eeg.pontonInfo, KepCommType)).map(r => r.status == 200)
    else Future.successful(true)

  def apply(accounts: KeycloakAccounts): Behavior[Command] = {
    Behaviors.setup[Command] { context =>
      implicit def system: ActorSystem[Nothing] = context.system

      implicit def ec: ExecutionContext = system.executionContext

      val adminClient = AdminEegServiceClient(GrpcClientSettings.fromConfig("register.RegisterEegService"))
      val eegClient = RegisterEegServiceClient(GrpcClientSettings.fromConfig("register.RegisterEegService"))
      val pontonClient = RegisterPontonServiceClient(GrpcClientSettings.fromConfig("register.RegisterPontonService"))

      // This is the only RegisterService actor: an exception escaping a message
      // must not stop it. Resume keeps the behaviour and the gRPC clients; the
      // actor holds no state that a failed message could leave inconsistent.
      Behaviors.withMdc[Command]((message: Command) => message.logFields)(Behaviors.supervise(Behaviors.receiveMessage[Command] { message => {
        message match {
          case RegisterEeg(eeg, replyTo) if eeg.online && eeg.pontonInfo.pontonCommType == PontonCommType.MAIL =>
            replyTo ! EegRegisterError(400, MailNotSupported)

          case RegisterEeg(eeg, replyTo) if eeg.grid.allocation == GridAllocationType.STATIC =>
            replyTo ! EegRegisterError(400, StaticAllocationRefused)

          // checked before the community is registered: afterwards it could get no login
          case RegisterEeg(eeg, replyTo) if validTenant(eeg.tenant).isEmpty =>
            replyTo ! EegRegisterError(400, "Tenant ungültig")

          case RegisterEeg(eeg, replyTo) => {
            // the tenant as the logins get it: spaces around it must not pass the backend's check
            val tenant = validTenant(eeg.tenant).get
            val request = RegisterEegRequest(tenant, eeg.rcNumber.toUpperCase(Locale.ROOT), eeg.communityId, eeg.name, eeg.description,
              eeg.accountInfo.iban, eeg.accountInfo.owner, eeg.accountInfo.sepa,
              GrpcLegal(eeg.businessInfo.legal), GrpcSettlement(eeg.businessInfo.settlementInterval),
              eeg.grid.id, eeg.grid.name, GrpcGridArea(eeg.grid.area),
              // STATIC is refused above (E6)
              RegisterEegRequest.GRID_ALLOCATION.DYNAMIC, s"${eeg.user.firstname} ${eeg.user.lastname}", eeg.contact.street, eeg.contact.streetNumber, eeg.contact.city, eeg.contact.zip,
              eeg.user.email, eeg.contact.web, eeg.contact.phone, eeg.online,
            )

            context.log.info(s"Register new EEG ${request.rcNumber} (tenant ${request.tenant})")

            (for {
              eegStatus <- eegClient.register(request).map(_.status)
              // Ponton and Keycloak only for a community that was created
              pontonReply <- if (eegStatus == 201) registerPonton(eeg, pontonClient) else Future.successful(false)
            } yield (eegStatus, pontonReply)).onComplete {
              case Success((EegExistsStatus, _)) =>
                replyTo ! EegRegisterError(EegExistsStatus, eegAlreadyRegistered(request.tenant, eeg.rcNumber))
              // With a list of accounts (platform#166) exactly these get a login, without one the contact; all of them
              // with the community's tenant.
              case Success((_, state)) if state =>
                replyTo ! EegRegistered(201, "", setupAccounts(accounts, tenant, registrationLogins(eeg)))
              case Failure(e) =>
                log.error("Failure Create User", e)
                replyTo ! EegRegisterError(UpstreamFailed, s"Creating Tenant failed! ${e.getMessage}")
              case Success((status, _)) =>
                log.error(s"Error creating EEG (backend status $status, no Ponton registration)")
                replyTo ! EegRegisterError(UpstreamFailed, "Creating Tenant failed!")
            }(LogContext.inherited(ec))
          }

          case AddAccount(tenant, user, replyTo) if validTenant(tenant).isEmpty =>
            replyTo ! AddAccountResponse(400, AccountResult(user.email, FailedStatus, "EEG fehlt oder ungültig"))

          case AddAccount(tenant, user, replyTo) =>
            val outcome = setupAccount(accounts, validTenant(tenant).get, login(user), accountGroups(accounts))
            val status = if (outcome.result.status != FailedStatus) 200
              else if (invalidAccount(user).isDefined) 400
              else if (outcome.refused) 409 else 500
            replyTo ! AddAccountResponse(status, outcome.result)

          case ListAccounts(tenant, replyTo) if validTenant(tenant).isEmpty =>
            replyTo ! ListAccountsResponse(400, Nil, "EEG fehlt oder ungültig")

          case ListAccounts(tenant, replyTo) =>
            Try(accounts.listAccounts(validTenant(tenant).get)) match {
              case Success(accounts) => replyTo ! ListAccountsResponse(200, accounts)
              case Failure(e) =>
                log.error(s"Listing the accounts of tenant ${tenant.toUpperCase(Locale.ROOT)} failed", e)
                replyTo ! ListAccountsResponse(500, Nil, "Accounts konnten nicht geladen werden")
            }

          case ResendPasswordMail(tenant, username, replyTo) if validTenant(tenant).isEmpty || username.trim.isEmpty =>
            replyTo ! PasswordMailResponse(400, "EEG oder Benutzername fehlt oder ungültig")

          case ResendPasswordMail(tenant, username, replyTo) =>
            Try(accounts.resendPasswordMail(validTenant(tenant).get, username.trim)) match {
              case Success(_) => replyTo ! PasswordMailResponse(200, "")
              case Failure(e: KeycloakClient.AccountRefused) => replyTo ! PasswordMailResponse(409, e.getMessage)
              case Failure(e) =>
                log.error(s"Sending the set-password mail for tenant ${tenant.toUpperCase(Locale.ROOT)} failed", e)
                replyTo ! PasswordMailResponse(UpstreamFailed, PasswordMailFailed)
            }

          case PontonRegister(_, _, pontonInfo, replyTo) if pontonInfo.pontonCommType == PontonCommType.MAIL =>
            replyTo ! PontonRegisterResponse(400, MailNotSupported)

          // NONE is no communication type for eda-xp: registering it would store "NONE" as type.
          case PontonRegister(_, _, pontonInfo, replyTo) if pontonInfo.pontonCommType == PontonCommType.NONE =>
            replyTo ! PontonRegisterResponse(400, NoPontonSelected)

          case PontonRegister(tenant, rcNumber, pontonInfo, replyTo) =>
            pontonClient.register(pontonRequest(rcNumber, pontonInfo, pontonInfo.pontonCommType.toString)).onComplete {
              case Success(value) if value.status == 200 => {
                adminClient.updateValue(UpdateEegRequest(
                  updateClass = UpdateEegRequest.UPDATE_CLASS.EEG,
                  tenant = tenant,
                  value = Map("online" -> "true"),
                )) onComplete {
                  case Success(update) if update.status == 200 || update.status == 201 =>
                    replyTo ! PontonRegisterResponse(value.status, value.message)
                  case Success(update) => replyTo ! PontonRegisterResponse(UpstreamFailed, update.message)
                  case Failure(ex) => replyTo ! PontonRegisterResponse(UpstreamFailed, ex.getMessage)
                }
              }
              case Success(value) => replyTo ! PontonRegisterResponse(UpstreamFailed, value.message)
              case Failure(exception) => replyTo ! PontonRegisterResponse(UpstreamFailed, exception.getMessage)
            }
        }
        Behaviors.same
      }
      }).onFailure[Exception](SupervisorStrategy.resume))
    }
  }
}
