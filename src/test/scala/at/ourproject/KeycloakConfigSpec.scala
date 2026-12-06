package at.ourproject

import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class KeycloakConfigSpec extends AnyWordSpecLike with Matchers {

  private def conf(secretLine: String) = ConfigFactory.parseString(
    s"""keycloak {
       |  url = "http://localhost:7080/"
       |  realm = "EEGFaktura"
       |  clientId = "admin-cli"
       |  $secretLine
       |}""".stripMargin)

  "adminConfigFrom" should {
    "fail when the secret is missing" in {
      an[IllegalStateException] should be thrownBy KeycloakConfig.adminConfigFrom(conf(""))
    }

    "fail when the secret is empty" in {
      an[IllegalStateException] should be thrownBy KeycloakConfig.adminConfigFrom(conf("secret = \"  \""))
    }

    "use the configured secret" in {
      KeycloakConfig.adminConfigFrom(conf("secret = \"test-only\"")).clientSecret shouldBe "test-only"
    }

    "not ship a default secret in reference.conf" in {
      val reference = ConfigFactory.parseResources("reference.conf").resolve(ConfigResolveOptions.noSystem())
      reference.hasPath("keycloak.url") shouldBe true // the bundled defaults were found
      reference.hasPath("keycloak.secret") shouldBe false
    }
  }

  private def authenticatorConf(extra: String) = ConfigFactory.parseString(
    s"""keycloakAuthenticator {
       |  url = "https://login.test.local/"
       |  realm = "EEGFaktura"
       |  clientId = "at.ourproject.vfeeg.admin"
       |  $extra
       |}""".stripMargin)

  "tokenCheckFrom" should {
    "derive the issuer and the JWKS URL from url and realm" in {
      val check = KeycloakConfig.tokenCheckFrom(authenticatorConf(""))
      check.issuer shouldBe "https://login.test.local/realms/EEGFaktura"
      check.jwksUrl shouldBe "https://login.test.local/realms/EEGFaktura/protocol/openid-connect/certs"
      check.audience shouldBe "at.ourproject.vfeeg.admin"
    }

    "take the JWKS URL as given, the issuer stays" in {
      val check = KeycloakConfig.tokenCheckFrom(authenticatorConf("jwksUrl = \"http://keycloak.svc/certs\""))
      check.issuer shouldBe "https://login.test.local/realms/EEGFaktura"
      check.jwksUrl shouldBe "http://keycloak.svc/certs"
    }
  }
}
