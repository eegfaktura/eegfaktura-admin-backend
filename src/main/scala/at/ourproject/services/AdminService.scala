package at.ourproject.services

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.grpc.GrpcClientSettings
import at.ourproject.admin.{AdminEegServiceClient, UpdateEegRequest}
import at.ourproject.routes.{UpdateClassEnum, UpdateMessage}

import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success}

object AdminService {

  trait Command

  case class MessageUpdate(updateMsg: UpdateMessage, replyTo: ActorRef[Command]) extends Command

  case object MessageUpdateOk extends Command

  /** cause: the exception of a failed call, for the error line; none when the backend refused the update. */
  case class MessageUpdateFail(status: Int, msg: String, cause: Option[Throwable] = None) extends Command

  private val GrpcUpdateClass: Map[UpdateClassEnum.Value, UpdateEegRequest.UPDATE_CLASS] = Map(
    UpdateClassEnum.PROCESSSTATUS -> UpdateEegRequest.UPDATE_CLASS.PROCESSSTATUS,
    UpdateClassEnum.INACTIVESINCE -> UpdateEegRequest.UPDATE_CLASS.INACTIVESINCE,
    UpdateClassEnum.ACTIVESINCE -> UpdateEegRequest.UPDATE_CLASS.ACTIVESINCE,
    UpdateClassEnum.PARTICIPANT -> UpdateEegRequest.UPDATE_CLASS.PARTICIPANT,
    UpdateClassEnum.EEG -> UpdateEegRequest.UPDATE_CLASS.EEG)

  /** An EEG update names no participant; only the updates of a metering point name one. */
  private def request(msg: UpdateMessage): UpdateEegRequest = {
    val c = msg.updateClass
    UpdateEegRequest(
      updateClass = GrpcUpdateClass(c),
      tenant = msg.tenant,
      participantId = if (c == UpdateClassEnum.EEG) None else msg.participantId,
      meteringPoint = if (c == UpdateClassEnum.EEG || c == UpdateClassEnum.PARTICIPANT) None else msg.meteringPoint,
      value = msg.value,
    )
  }

  def apply(): Behavior[Command] = Behaviors.setup[Command] { context =>
    implicit def system: ActorSystem[Nothing] = context.system

    implicit def ec: ExecutionContext = system.executionContext

    val adminClient = AdminEegServiceClient(GrpcClientSettings.fromConfig("register.RegisterEegService"))

    Behaviors.receiveMessage {
      case MessageUpdate(msg, replyTo) =>
        adminClient.updateValue(request(msg)) onComplete {
          case Success(reply) if reply.status == 200 || reply.status == 201 => replyTo ! MessageUpdateOk
          case Success(reply) => replyTo ! MessageUpdateFail(reply.status, reply.message)
          case Failure(ex) => replyTo ! MessageUpdateFail(500, ex.getMessage, Some(ex))
        }
        Behaviors.same
    }
  }
}
