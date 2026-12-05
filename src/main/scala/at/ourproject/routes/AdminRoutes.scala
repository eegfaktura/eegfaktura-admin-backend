package at.ourproject.routes

import org.apache.pekko.actor.typed.scaladsl.AskPattern.Askable
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Scheduler}
import org.apache.pekko.http.scaladsl.model.{StatusCode, StatusCodes}
import org.apache.pekko.http.scaladsl.server.Directives._
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.server.directives.Credentials
import org.apache.pekko.util.Timeout
import at.ourproject.dao.Dao
import at.ourproject.logging.AccessLog
import at.ourproject.routes.UpdateClassEnum.UpdateClassEnum
import at.ourproject.services.AdminService
import com.github.pjfanning.pekkohttpcirce.FailFastCirceSupport._
import io.circe.generic.auto._
import io.circe.{Decoder, Encoder}
import org.slf4j.{Logger, LoggerFactory}

import scala.concurrent.{ExecutionContext, Future}

object UpdateClassEnum extends Enumeration {
  type UpdateClassEnum = Value

  implicit val decoder: Decoder[Value] = Decoder.decodeEnumeration(this)
  implicit val encoder: Encoder[Value] = Encoder.encodeEnumeration(this)

  val PROCESSSTATUS: UpdateClassEnum.Value = Value("PROCESSSTATUS")
  val INACTIVESINCE: UpdateClassEnum.Value = Value("INACTIVESINCE")
  val ACTIVESINCE: UpdateClassEnum.Value = Value("ACTIVESINCE")
  val PARTICIPANT: UpdateClassEnum.Value = Value("PARTICIPANT")
  val EEG: UpdateClassEnum.Value = Value("EEG")
}

case class UpdateMessage(updateClass: UpdateClassEnum, tenant: String, participantId: Option[String], meteringPoint: Option[String], value: Map[String, String])

class AdminRoutes(daos: Dao, akkaAuthenticator: Credentials => Future[Option[AuthenticatedUser]], admin: ActorRef[AdminService.Command]) (implicit val system: ActorSystem[_], val ex: ExecutionContext) extends Router {
  private implicit val timeout: Timeout = Timeout.create(system.settings.config.getDuration("app.routes.ask-timeout"))
  implicit val scheduler: Scheduler = system.scheduler

  import at.ourproject.json.JsonFormater._

  val log: Logger = LoggerFactory.getLogger(getClass)

  // The row read back after the update; 404 when there is none.
  private def found[T: Encoder](row: Future[Option[T]]): Route =
    onSuccess(row) {
      case Some(value) => complete(value)
      case None => complete(StatusCodes.NotFound)
    }

  // A POST with an update: the backend applies it, then `readBack` answers. A refused or failed update answers with the
  // status the backend or the call gave (an error status; anything else as 500).
  private def update(readBack: UpdateMessage => Route): Route =
    pathEndOrSingleSlash {
      post {
        AccessLog.withTenant(entity(as[UpdateMessage]))(_.tenant) { updateMsg =>
          onSuccess(admin.ask[AdminService.Command](ref => AdminService.MessageUpdate(updateMsg, ref))) {
            case AdminService.MessageUpdateOk => readBack(updateMsg)
            case AdminService.MessageUpdateFail(status, reason, cause) =>
              log.error("Message Update Failed - {}", reason, cause.orNull)
              complete(AdminRoutes.errorStatus(status))
          }
        }
      }
    }

  private val adminRoutes = concat(
    pathPrefix("admin") {
      KeycloakJwtAuthenticator.authenticated(akkaAuthenticator) { user: AuthenticatedUser =>
        RoleDirectives.requireSuperuser(user) {
        AccessLog.path("master", "update") {
          update(m => found(daos.meteringRepository.getMeteringPoint(m.tenant, m.participantId.getOrElse(""), m.meteringPoint.getOrElse(""))))
        } ~
        AccessLog.path("master", "update", "participant") {
          update(m => found(daos.participantRepository.getById(m.participantId.getOrElse(""))))
        }
              }
      }
    }
  )
  override def route: Route = adminRoutes
}

object AdminRoutes {
  /** The HTTP status of a refused or failed update: the given one if it is a client or server error, else 500. */
  def errorStatus(status: Int): StatusCode =
    StatusCodes.getForKey(status).filter(_.isFailure).getOrElse(StatusCodes.InternalServerError)
}
