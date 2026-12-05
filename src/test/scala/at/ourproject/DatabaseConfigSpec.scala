package at.ourproject

import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class DatabaseConfigSpec extends AnyWordSpecLike with Matchers {

  private def conf(lines: String) = ConfigFactory.parseString(
    s"""slick.pgsql.vfeeg.properties {
       |  serverName = "localhost"
       |  $lines
       |}""".stripMargin)

  "requireDatabaseCredentials" should {
    "fail when the password is missing" in {
      val e = the[IllegalStateException] thrownBy KeycloakConfig.requireDatabaseCredentials(conf("user = \"u\""))
      e.getMessage should include("DATABASE_PASSWORD")
    }

    "fail when the user is missing" in {
      an[IllegalStateException] should be thrownBy KeycloakConfig.requireDatabaseCredentials(conf("password = \"pw\""))
    }

    "fail when the password is empty" in {
      an[IllegalStateException] should be thrownBy KeycloakConfig.requireDatabaseCredentials(conf("user = \"u\"\npassword = \"  \""))
    }

    "accept configured credentials" in {
      noException should be thrownBy KeycloakConfig.requireDatabaseCredentials(conf("user = \"u\"\npassword = \"pw\""))
    }

    "not ship default credentials in reference.conf" in {
      val reference = ConfigFactory.parseResources("reference.conf").resolve(ConfigResolveOptions.noSystem())
      reference.hasPath("slick.pgsql.vfeeg.properties.serverName") shouldBe true // the bundled defaults were found
      reference.hasPath("slick.pgsql.vfeeg.properties.password") shouldBe false
      reference.hasPath("slick.pgsql.vfeeg.properties.user") shouldBe false
    }
  }
}
