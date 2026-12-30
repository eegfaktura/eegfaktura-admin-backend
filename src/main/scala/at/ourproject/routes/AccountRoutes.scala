package at.ourproject.routes

import at.ourproject.logging.AccessLog
import at.ourproject.services.AccountService._
import at.ourproject.services.RegisterService
import at.ourproject.services.RegisterService.AccountUser
import com.github.pjfanning.pekkohttpcirce.FailFastCirceSupport._
import io.circe.generic.auto._
import org.apache.pekko.actor.typed.scaladsl.AskPattern.Askable
import org.apache.pekko.actor.typed.{ActorRef, Scheduler}
import org.apache.pekko.http.scaladsl.server.Directives._
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.util.Timeout

object AccountRoutes {
  case class Username(username: String)
  case class Lock(username: String, locked: Boolean)
  case class Update(username: String, firstname: String, lastname: String, email: String)

  /** The changes to existing accounts below `/eeg`; the caller has checked the role, `by` is the person's Keycloak id. */
  def apply(node: ActorRef[RegisterService.Command], by: String)(implicit timeout: Timeout, scheduler: Scheduler): Route = {
    def change(message: ActorRef[RegisterService.Command] => Request): Route =
      onSuccess(node.ask(message).mapTo[AccountReply]) { res =>
        if (res.code == 200) complete(res) else complete(Router.errorStatus(res.code), res)
      }

    concat(
      (AccessLog.path("passwordMail") & post & AccessLog.tenantParameter & entity(as[Username])) { (tenant, account) =>
        change(ResendPasswordMail(tenant, account.username, by, _))
      },
      (AccessLog.path("account", "remove") & post & AccessLog.tenantParameter & entity(as[Username])) { (tenant, account) =>
        change(RemoveAccount(tenant, account.username, by, _))
      },
      (AccessLog.path("account", "lock") & post & entity(as[Lock])) { lock =>
        change(LockAccount(lock.username, lock.locked, by, _))
      },
      (AccessLog.path("account", "update") & post & entity(as[Update])) { u =>
        change(UpdateAccount(u.username, AccountUser(u.firstname, u.lastname, u.email), by, _))
      },
      (AccessLog.path("accounts", "search") & get & parameter("q")) { text =>
        onSuccess(node.ask(SearchAccounts(text, _)).mapTo[SearchReply]) { res =>
          if (res.code == 200) complete(res.result) else complete(Router.errorStatus(res.code), AccountReply(res.code, res.message))
        }
      }
    )
  }
}
