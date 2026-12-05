package at.ourproject.routes

import org.apache.pekko.http.scaladsl.server.Directive1
import org.apache.pekko.http.scaladsl.server.Directives._
import org.apache.pekko.http.scaladsl.server.directives.Credentials
import at.ourproject.logging.{AccessLog, LogContext}
import com.nimbusds.jose.{JWSAlgorithm, KeySourceException}
import com.nimbusds.jose.jwk.source.{JWKSource, JWKSourceBuilder}
import com.nimbusds.jose.proc.{JWSVerificationKeySelector, SecurityContext}
import com.nimbusds.jwt.proc.{DefaultJWTClaimsVerifier, DefaultJWTProcessor}
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jose.util.ResourceRetriever
import org.slf4j.LoggerFactory

import java.net.URL
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters._

case class AuthenticatedUser(subject: String, preferredUsername: Option[String], claims: Map[String, Any])

object KeycloakJwtAuthenticator {
  /** The token check of every protected route; puts the token's client (azp) into the access line. */
  def authenticated(authenticator: Credentials => Future[Option[AuthenticatedUser]]): Directive1[AuthenticatedUser] =
    authenticateOAuth2Async(realm = "keycloak", authenticator = authenticator).flatMap { user =>
      AccessLog.client(user.claims.get("azp").map(String.valueOf)).tflatMap(_ => provide(user))
    }
}

// jwksRetriever: how the JWKS is fetched; None is the library's default (500 ms timeouts), tests give longer ones.
class KeycloakJwtAuthenticator(jwksUrl: String, expectedIssuer: String, expectedAudience: String,
                               jwksRetriever: Option[ResourceRetriever] = None)(implicit ec: ExecutionContext) {

  private val log = LoggerFactory.getLogger(getClass)

  // caches the keys and fetches them again for an unknown key id (key rotation)
  private val jwkSource: JWKSource[SecurityContext] = {
    val url = new URL(jwksUrl)
    jwksRetriever.fold(JWKSourceBuilder.create[SecurityContext](url))(JWKSourceBuilder.create[SecurityContext](url, _)).build()
  }
  private val jwtProcessor = {
    val p = new DefaultJWTProcessor[SecurityContext]()
    p.setJWSKeySelector(new JWSVerificationKeySelector[SecurityContext](JWSAlgorithm.RS256, jwkSource))
    // exp and iss required, the issuer exactly, the audience among aud; no clock skew: a token is expired at exp
    val claims = new DefaultJWTClaimsVerifier[SecurityContext](expectedAudience,
      new JWTClaimsSet.Builder().issuer(expectedIssuer).build(), Set("exp", "iss").asJava)
    claims.setMaxClockSkew(0)
    p.setJWTClaimsSetVerifier(claims)
    p
  }

  // Validate token and return JWTClaimsSet on success
  private def validateAndGetClaims(token: String): Future[JWTClaimsSet] = Future {
    val signedJWT = SignedJWT.parse(token)

    // Log header fields (kid, alg)
    val kid = Option(signedJWT.getHeader.getKeyID).getOrElse("<no-kid>")
    val alg = Option(signedJWT.getHeader.getAlgorithm).map(_.getName).getOrElse("<no-alg>")
    log.debug("Parsed token header: kid={}, alg={}", kid, alg)

    // Inspect unverified claims for quick debugging (this doesn't verify signature)
    val unverifiedClaims = Option(signedJWT.getJWTClaimsSet)
    unverifiedClaims.foreach { c =>
      val iss = Option(c.getIssuer).getOrElse("")
      val aud = Option(c.getAudience).map(_.asScala.mkString(",")).getOrElse("")
      val exp = Option(c.getExpirationTime).map(_.toString).getOrElse("<none>")
      log.debug("Unverified claims: iss={}, aud={}, exp={}", iss, aud, exp)
    }

    try {
      // signature (via the key selector) and claims (via the claims verifier)
      val claims = jwtProcessor.process(signedJWT, null)
      log.debug("Token validated successfully (kid={})", kid)
      claims
    } catch {
      // the keys could not be fetched: no verdict on the token, Keycloak or the JWKS URL is the problem
      case e: KeySourceException =>
        log.error("Token keys could not be fetched (kid={}): {}", kid, e.toString)
        throw e
      case e: Exception =>
        log.warn("Token refused (kid={}): {}", kid, e.toString)
        throw e
    }
  }(LogContext.inherited(ec))

  // Extract user principal (adapt to your needs)
  private def claimsToUser(claims: JWTClaimsSet): AuthenticatedUser = {
    val subject = Option(claims.getSubject).getOrElse("")
    val preferredUsername = Option(claims.getStringClaim("preferred_username"))
    // Convert all claims to a Scala Map (careful with nested objects; keep them as Java Maps/lists)
    val allClaims = Option(claims.getClaims).map(_.asScala.toMap).getOrElse(Map.empty).view.mapValues(_.asInstanceOf[Any]).toMap
    AuthenticatedUser(subject, preferredUsername, allClaims)
  }

  // Authenticator used by Akka HTTP authenticateOAuth2Async
  def authenticate(credentials: Credentials): Future[Option[AuthenticatedUser]] = credentials match {
    case Credentials.Provided(token) =>
      validateAndGetClaims(token)
        .map(claims => Some(claimsToUser(claims)))
        .recover { case _ => None }
    case _ =>
      Future.successful(None)
  }
}
