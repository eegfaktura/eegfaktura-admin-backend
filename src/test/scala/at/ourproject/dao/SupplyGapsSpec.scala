package at.ourproject.dao

import java.sql.Date
import java.time.LocalDate

import java.sql.SQLException

import ch.qos.logback.classic.Level
import at.ourproject.testsupport.LogCapture
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class SupplyGapsSpec extends AnyWordSpecLike with Matchers with ScalaFutures {
  import scala.concurrent.ExecutionContext.Implicits.global
  import scala.concurrent.Future

  private def meter(id: String, participantId: String = "p-1", tenant: String = "TE100002") =
    EegMeteringPoint(tenant, id, "CONSUMPTION", "ACTIVE", None, participantId, "ACTIVE", None, None)
  private def row(id: String, from: String, to: String, participantId: String = "p-1", tenant: String = "TE100002") =
    GapRow(tenant, id, participantId, Date.valueOf(from), Date.valueOf(to))

  "the gap query" should {
    "read base.meteringpoint_gap with its five columns" in {
      object Q extends GapsTable with Profile { override val profile = slick.jdbc.PostgresProfile }
      import Q.profile.api._
      val sql = Q.gapsOfParticipant("TE100002", "p-1").result.statements.head
      sql should include(""""base"."meteringpoint_gap"""")
      Seq("tenant", "metering_point_id", "participant_id", "gap_from", "gap_to").foreach(c => sql should include(s""""$c""""))
    }
  }

  "orNoneIfTableMissing" should {
    val missing = new SQLException("relation \"base.meteringpoint_gap\" does not exist", "42P01")

    "answer no gaps, with one warning per outage, while the table is missing" in {
      LogCapture(classOf[SupplyGaps.type].getName.stripSuffix("$"), Some(Level.WARN)) { log =>
        SupplyGaps.orNoneIfTableMissing(Future.successful(Nil)).futureValue // a new outage, whatever ran before
        SupplyGaps.orNoneIfTableMissing(Future.failed(missing)).futureValue shouldBe empty
        SupplyGaps.orNoneIfTableMissing(Future.failed(new RuntimeException("wrapped", missing))).futureValue shouldBe empty
        log.events.map(_.getLevel) shouldBe List(Level.WARN)
      }
    }

    "warn again after a successful read" in {
      LogCapture(classOf[SupplyGaps.type].getName.stripSuffix("$"), Some(Level.WARN)) { log =>
        SupplyGaps.orNoneIfTableMissing(Future.successful(Nil)).futureValue
        SupplyGaps.orNoneIfTableMissing(Future.failed(missing)).futureValue
        SupplyGaps.orNoneIfTableMissing(Future.successful(Nil)).futureValue
        SupplyGaps.orNoneIfTableMissing(Future.failed(missing)).futureValue
        log.events.size shouldBe 2
      }
    }

    "pass the rows of an existing table through" in {
      val rows = Seq(row("m-1", "2026-01-10", "2026-01-20"))
      SupplyGaps.orNoneIfTableMissing(Future.successful(rows)).futureValue shouldBe rows
    }

    "still fail on any other error" in {
      val other = new SQLException("connection refused", "08001")
      SupplyGaps.orNoneIfTableMissing(Future.failed(other)).failed.futureValue shouldBe other
    }
  }

  "attach" should {
    "give each meter its own gaps, ascending by from" in {
      val rows = Seq(
        row("m-1", "2026-03-01", "2026-03-05"),
        row("m-2", "2026-02-01", "2026-02-02"),
        row("m-1", "2026-01-10", "2026-01-20"))

      val result = SupplyGaps.attach(Seq(meter("m-1"), meter("m-2")), rows)

      result.map(m => m.meteringPoint -> m.gaps) shouldBe Seq(
        "m-1" -> Seq(SupplyGap(LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 20)), SupplyGap(LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 5))),
        "m-2" -> Seq(SupplyGap(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 2))))
    }

    "ignore gaps of another participant or tenant at the same metering point" in {
      val rows = Seq(
        row("m-1", "2026-01-10", "2026-01-20", participantId = "p-2"),
        row("m-1", "2026-01-10", "2026-01-20", tenant = "TE100003"))

      SupplyGaps.attach(Seq(meter("m-1")), rows).head.gaps shouldBe empty
    }

    "leave a meter without gaps with an empty list" in {
      SupplyGaps.attach(Seq(meter("m-1")), Nil) shouldBe Seq(meter("m-1"))
    }
  }
}
