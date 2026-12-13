package at.ourproject.routes

import at.ourproject.dao.{Dao, Db, EegMeteringPoint, EegParticipant, MetersRepository, ParticipantsRepository, SupplyGap}
import at.ourproject.services.AdminService
import at.ourproject.testsupport.RouteCalls
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.model.{StatusCode, StatusCodes}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import slick.jdbc.PostgresProfile

import scala.concurrent.{ExecutionContext, Future}

// The rows read back after an accepted update: found 200 with the row, not found 404 (was 500).
class AdminRoutesSpec extends AnyWordSpecLike with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit("AdminRoutesSpec", ConfigFactory.load())
  private implicit val system: ActorSystem[Nothing] = testKit.system
  private implicit val ec: ExecutionContext = system.executionContext

  override def afterAll(): Unit = testKit.shutdownTestKit()

  // the backend's answer to every update; accepted unless a test says otherwise
  @volatile private var answer: AdminService.Command = AdminService.MessageUpdateOk
  private val admin = testKit.spawn(Behaviors.receiveMessage[AdminService.Command] {
    case AdminService.MessageUpdate(_, replyTo) => replyTo ! answer; Behaviors.same
    case _ => Behaviors.same
  })

  private def answering[T](reply: AdminService.Command)(test: => T): T = {
    answer = reply
    try test finally answer = AdminService.MessageUpdateOk
  }

  private val meter = EegMeteringPoint("TE100002", "AT0030000000000000000000000000001", "CONSUMPTION", "ACTIVE", None, "p-1",
    "ACTIVE", None, None)
  private val participant = EegParticipant("p-1", "TE100002", "Max", "Muster", "EEG_PRIVATE", "ACTIVE", Seq(meter))

  // no database: the two repositories answer from the given rows
  private def daos(p: Option[EegParticipant], m: Option[EegMeteringPoint]): Dao = new Dao with Db {
    override val db = null
    override val profile = PostgresProfile
    override def executionContext: ExecutionContext = ec
    override def participantRepository: ParticipantsRepository = new ParticipantsRepository(null, PostgresProfile) {
      override def getById(id: String): Future[Option[EegParticipant]] = Future.successful(p.filter(_.id == id))
    }
    override def meteringRepository: MetersRepository = new MetersRepository(null, PostgresProfile) {
      override def getMeteringPoint(tenant: String, participantId: String, meteringPoint: String): Future[Option[EegMeteringPoint]] =
        Future.successful(m.filter(r => r.tenant == tenant && r.participantId == participantId && r.meteringPoint == meteringPoint))
    }
  }

  private def post(dao: Dao, uri: String, body: String): (StatusCode, String) =
    RouteCalls.call(new AdminRoutes(dao, RouteCalls.superuser, admin).route, RouteCalls.post(uri, body))

  private val participantUpdate =
    """{"updateClass":"PARTICIPANT","tenant":"TE100002","participantId":"p-1","value":{"firstname":"Max"}}"""
  private val meterUpdate =
    """{"updateClass":"PROCESSSTATUS","tenant":"TE100002","participantId":"p-1","meteringPoint":"AT0030000000000000000000000000001","value":{"status":"ACTIVE"}}"""

  "POST /admin/master/update/participant" should {
    "answer 200 with the participant and its meters" in {
      val (status, body) = post(daos(Some(participant), None), "/admin/master/update/participant", participantUpdate)
      status shouldBe StatusCodes.OK
      val json = RouteCalls.json(body).hcursor
      json.get[String]("id") shouldBe Right("p-1")
      json.downField("meters").downArray.get[String]("meteringPoint") shouldBe Right("AT0030000000000000000000000000001")
    }

    "answer 404 when the participant is not found" in {
      post(daos(None, None), "/admin/master/update/participant", participantUpdate)._1 shouldBe StatusCodes.NotFound
    }
  }

  "POST /admin/master/update" should {
    "answer 200 with the metering point" in {
      val (status, body) = post(daos(None, Some(meter)), "/admin/master/update", meterUpdate)
      status shouldBe StatusCodes.OK
      RouteCalls.json(body).hcursor.get[String]("meteringPoint") shouldBe Right("AT0030000000000000000000000000001")
    }

    "carry the gaps of the metering point as dates, [] without gaps" in {
      val gaps = Seq(SupplyGap(java.time.LocalDate.of(2026, 1, 5), java.time.LocalDate.of(2026, 1, 9)))
      val withGaps = post(daos(None, Some(meter.copy(gaps = gaps))), "/admin/master/update", meterUpdate)._2
      RouteCalls.json(withGaps).hcursor.downField("gaps").focus.map(_.noSpaces) shouldBe Some("""[{"from":"2026-01-05","to":"2026-01-09"}]""")
      val without = post(daos(None, Some(meter)), "/admin/master/update", meterUpdate)._2
      RouteCalls.json(without).hcursor.downField("gaps").focus.map(_.noSpaces) shouldBe Some("[]")
    }

    "answer 404 when the metering point is not found" in {
      post(daos(None, None), "/admin/master/update", meterUpdate)._1 shouldBe StatusCodes.NotFound
    }
  }

  "a refused or failed update" should {
    "answer with the backend's error status, on both routes" in {
      answering(AdminService.MessageUpdateFail(404, "participant unknown")) {
        post(daos(Some(participant), Some(meter)), "/admin/master/update", meterUpdate)._1 shouldBe StatusCodes.NotFound
        post(daos(Some(participant), Some(meter)), "/admin/master/update/participant", participantUpdate)._1 shouldBe StatusCodes.NotFound
      }
      answering(AdminService.MessageUpdateFail(400, "invalid value")) {
        post(daos(Some(participant), None), "/admin/master/update/participant", participantUpdate)._1 shouldBe StatusCodes.BadRequest
      }
      answering(AdminService.MessageUpdateFail(501, "class not supported")) {
        post(daos(Some(participant), Some(meter)), "/admin/master/update", meterUpdate)._1 shouldBe StatusCodes.NotImplemented
      }
    }

    "carry the backend's message as JSON {\"message\": ...}, on both routes" in {
      answering(AdminService.MessageUpdateFail(400, "invalid value")) {
        val (status, body) = post(daos(Some(participant), Some(meter)), "/admin/master/update", meterUpdate)
        status shouldBe StatusCodes.BadRequest
        RouteCalls.json(body).noSpaces shouldBe """{"message":"invalid value"}"""
        val (status2, body2) = post(daos(Some(participant), None), "/admin/master/update/participant", participantUpdate)
        status2 shouldBe StatusCodes.BadRequest
        RouteCalls.json(body2).noSpaces shouldBe """{"message":"invalid value"}"""
      }
    }

    "answer without a body when the backend sent no message" in {
      answering(AdminService.MessageUpdateFail(400, "")) {
        val (status, body) = post(daos(None, Some(meter)), "/admin/master/update", meterUpdate)
        status shouldBe StatusCodes.BadRequest
        body should not include "message"
      }
    }

    "not carry the message or cause of a failed call" in {
      answering(AdminService.MessageUpdateFail(500, "secret internal detail", Some(new RuntimeException("secret internal detail")))) {
        val (status, body) = post(daos(None, Some(meter)), "/admin/master/update", meterUpdate)
        status shouldBe StatusCodes.InternalServerError
        body should not include "secret internal detail"
      }
    }

    "answer 500 when the call failed, or the backend's status is no error status" in {
      answering(AdminService.MessageUpdateFail(500, "backend down", Some(new RuntimeException("backend down")))) {
        post(daos(None, Some(meter)), "/admin/master/update", meterUpdate)._1 shouldBe StatusCodes.InternalServerError
      }
      answering(AdminService.MessageUpdateFail(202, "accepted?")) {
        post(daos(None, Some(meter)), "/admin/master/update", meterUpdate)._1 shouldBe StatusCodes.InternalServerError
      }
      answering(AdminService.MessageUpdateFail(799, "unknown")) {
        post(daos(None, Some(meter)), "/admin/master/update", meterUpdate)._1 shouldBe StatusCodes.InternalServerError
      }
    }
  }

  "POST /admin/master/update/eeg" should {
    "no longer exist" in {
      post(daos(None, None), "/admin/master/update/eeg",
        """{"updateClass":"EEG","tenant":"TE100002","value":{"online":"true"}}""")._1 shouldBe StatusCodes.NotFound
    }
  }
}
