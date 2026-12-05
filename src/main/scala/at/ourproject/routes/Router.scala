package at.ourproject.routes

import org.apache.pekko.http.scaladsl.model.{StatusCode, StatusCodes}
import org.apache.pekko.http.scaladsl.server.Route

trait Router {
  def route: Route
}

object Router {
  /** The HTTP status of a refusal or failure: the given one if it is a client or server error, else 500. */
  def errorStatus(status: Int): StatusCode =
    StatusCodes.getForKey(status).filter(_.isFailure).getOrElse(StatusCodes.InternalServerError)
}
