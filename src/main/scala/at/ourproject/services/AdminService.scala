package at.ourproject.services

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.grpc.GrpcClientSettings
import at.ourproject.admin.{AdminEegServiceClient, UpdateEegRequest}
import io.circe.{Decoder, Encoder}

import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success}

object UpdateClassEnum extends Enumeration {
  type UpdateClassEnum = Value

  implicit val decoder: Decoder[Value] = Decoder.decodeEnumeration(this)
  implicit val encoder: Encoder[Value] = Encoder.encodeEnumeration(this)

  val PROCESSSTATUS: UpdateClassEnum.Value = Value("PROCESSSTATUS")
  val INACTIVESINCE: UpdateClassEnum.Value = Value("INACTIVESINCE")
  val ACTIVESINCE: UpdateClassEnum.Value = Value("ACTIVESINCE")
  val PARTICIPANT: UpdateClassEnum.Value = Value("PARTICIPANT")
  val EEG: UpdateClassEnum.Value = Value("EEG")
  val SUPPLYGAP: UpdateClassEnum.Value = Value("SUPPLYGAP")
}

case class UpdateMessage(updateClass: UpdateClassEnum.Value, tenant: String, participantId: Option[String], meteringPoint: Option[String], value: Map[String, String])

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
    UpdateClassEnum.EEG -> UpdateEegRequest.UPDATE_CLASS.EEG,
    UpdateClassEnum.SUPPLYGAP -> UpdateEegRequest.UPDATE_CLASS.SUPPLYGAP)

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
