package at.ourproject.dao

import java.sql.Date
import java.time.LocalDate

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class SupplyGapsSpec extends AnyWordSpecLike with Matchers {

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
