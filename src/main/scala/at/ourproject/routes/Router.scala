package at.ourproject.routes

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.http.scaladsl.model.{StatusCode, StatusCodes}
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.util.Timeout

trait Router {
  def route: Route
}

object Router {
  /** How long a route waits for the answer of an actor (`app.routes.ask-timeout`). */
  def askTimeout(system: ActorSystem[_]): Timeout = Timeout.create(system.settings.config.getDuration("app.routes.ask-timeout"))

  /** The HTTP status of a refusal or failure: the given one if it is a client or server error, else 500. */
  def errorStatus(status: Int): StatusCode =
    StatusCodes.getForKey(status).filter(_.isFailure).getOrElse(StatusCodes.InternalServerError)
}
