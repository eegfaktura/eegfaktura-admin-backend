package at.ourproject.testsupport

import at.ourproject.routes.{AuthenticatedUser, RoleDirectives}
import io.circe.Json
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.http.scaladsl.model.headers.{Authorization, OAuth2BearerToken}
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpMethods, HttpRequest, StatusCode}
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.server.directives.Credentials

import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Future}

/** Calls a route the way the server does (sealed: rejections become their status), without a socket. */
object RouteCalls {

  /** Any token is a superuser; without a token the call is refused. */
  val superuser: Credentials => Future[Option[AuthenticatedUser]] = {
    case _: Credentials.Provided =>
      Future.successful(Some(AuthenticatedUser("sub", None, Map("realm_access" ->
        java.util.Map.of("roles", java.util.List.of(RoleDirectives.SuperuserRole))))))
    case _ => Future.successful(None)
  }

  private val Bearer = Authorization(OAuth2BearerToken("token"))

  def post(uri: String, json: String): HttpRequest =
    HttpRequest(HttpMethods.POST, uri, List(Bearer), HttpEntity(ContentTypes.`application/json`, json))

  def get(uri: String): HttpRequest = HttpRequest(HttpMethods.GET, uri, List(Bearer))

  /** Status and body of the answer. */
  def call(route: Route, request: HttpRequest)(implicit system: ActorSystem[_]): (StatusCode, String) = {
    val response = Await.result(Route.toFunction(route).apply(request), 10.seconds)
    (response.status, Await.result(response.entity.toStrict(5.seconds), 10.seconds).data.utf8String)
  }

  /** The body as JSON; a body that is no JSON fails the test. */
  def json(body: String): Json = io.circe.parser.parse(body).fold(e => throw new AssertionError(s"no JSON: $body", e), identity)
}
