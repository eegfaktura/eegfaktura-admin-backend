package at.ourproject.routes

import org.apache.pekko.actor.typed.scaladsl.AskPattern.Askable
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Scheduler}
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.server.Directives._
import org.apache.pekko.http.scaladsl.server.{Directive0, Route}
import org.apache.pekko.http.scaladsl.server.directives.Credentials
import org.apache.pekko.util.Timeout
import at.ourproject.logging.AccessLog
import at.ourproject.services.RegisterService
import at.ourproject.services.RegisterService.{AccountUser, Eeg, PasswordMail, PontonRegInfo}
import com.github.pjfanning.pekkohttpcirce.FailFastCirceSupport._
import io.circe.generic.auto._

import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}

class RegistrationRoutes(akkaAuthenticator: Credentials => Future[Option[AuthenticatedUser]], node: ActorRef[RegisterService.Command])(implicit val system: ActorSystem[_], val ex: ExecutionContext) extends Router {
  private implicit val timeout: Timeout = Router.askTimeout(system)
  // Registration with several accounts and the account list make many Keycloak calls (and set-password mails):
  // they get more time than the other routes (platform#166): the actor 50 s, the request 55 s. Below the idle timeout
  // and the proxy read timeout (60 s).
  private val keycloakTimeout: Timeout = Timeout(50.seconds)
  private val keycloakRequest: Directive0 = withRequestTimeout(55.seconds)
  implicit val scheduler: Scheduler = system.scheduler

  private val registrationRoutes = {
    concat(
      pathPrefix("eeg") {
        RoleDirectives.superuserOnly(akkaAuthenticator) {
          AccessLog.path("register") {
            pathEndOrSingleSlash {
              post {
                keycloakRequest { AccessLog.withTenant(entity(as[Eeg]))(_.tenant) { eeg =>
                  val processFuture: Future[RegisterService.ResponseCommand] = node.ask(
                    ref => RegisterService.RegisterEeg(eeg, ref)
                  )(keycloakTimeout, scheduler).mapTo[RegisterService.ResponseCommand]
                  onSuccess(processFuture) {
                    case res: RegisterService.EegRegistered => complete(StatusCodes.Created, res)
                    case err: RegisterService.EegRegisterError => complete(Router.errorStatus(err.code), err)
                    case _ => complete(StatusCodes.InternalServerError)
                  }
                } }
              }
            }
          } ~
            AccessLog.path("ponton") {
              pathEndOrSingleSlash {
                post {
                  AccessLog.withTenant(entity(as[PontonRegInfo]))(_.tenant) { pontonRegInfo =>
                    val processFuture: Future[RegisterService.PontonRegisterResponse] = node.ask(
                      ref => RegisterService.PontonRegister(pontonRegInfo.tenant, pontonRegInfo.rcNumber, pontonRegInfo.pontonInfo, ref)
                    )(timeout, scheduler).mapTo[RegisterService.PontonRegisterResponse]
                    onSuccess(processFuture) { res =>
                      if (res.status == 200) complete(res) else complete(Router.errorStatus(res.status), res)
                    }
                  }
                }
              }
            } ~
            AccessLog.path("account") {
              pathEndOrSingleSlash {
                post { keycloakRequest {
                  AccessLog.tenantParameter { tenant =>
                    entity(as[AccountUser]) { user =>
                      val processFuture: Future[RegisterService.AddAccountResponse] = node.ask(
                        ref => RegisterService.AddAccount(tenant, user, ref)
                      )(keycloakTimeout, scheduler).mapTo[RegisterService.AddAccountResponse]
                      onSuccess(processFuture) { res =>
                        complete(StatusCodes.getForKey(res.status).getOrElse(StatusCodes.InternalServerError), res.result)
                      }
                    }
                  }
                } }
              }
            } ~
            AccessLog.path("passwordMail") {
              pathEndOrSingleSlash {
                post { keycloakRequest {
                  AccessLog.tenantParameter { tenant =>
                    entity(as[PasswordMail]) { mail =>
                      val processFuture: Future[RegisterService.PasswordMailResponse] = node.ask(
                        ref => RegisterService.ResendPasswordMail(tenant, mail.username, ref)
                      )(keycloakTimeout, scheduler).mapTo[RegisterService.PasswordMailResponse]
                      onSuccess(processFuture) { res =>
                        complete(StatusCodes.getForKey(res.status).getOrElse(StatusCodes.InternalServerError), res)
                      }
                    }
                  }
                } }
              }
            } ~
            AccessLog.path("accounts") {
              get { keycloakRequest {
                AccessLog.tenantParameter { tenant =>
                  val processFuture: Future[RegisterService.ListAccountsResponse] = node.ask(
                    ref => RegisterService.ListAccounts(tenant, ref)
                  )(keycloakTimeout, scheduler).mapTo[RegisterService.ListAccountsResponse]
                  onSuccess(processFuture) { res =>
                    if (res.status == 200) complete(res.accounts)
                    else complete(StatusCodes.getForKey(res.status).getOrElse(StatusCodes.InternalServerError), res.message)
                  }
                }
              } }
            }
        }
      }
    )
  }

  override def route: Route = registrationRoutes
}
