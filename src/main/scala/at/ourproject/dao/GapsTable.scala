package at.ourproject.dao

import java.time.LocalDate

import slick.lifted.ProvenShape

/** A stored supply gap of a metering point (platform#310); the table belongs to eegfaktura-backend, read only here. */
case class SupplyGap(from: LocalDate, to: LocalDate)

/** A row of base.meteringpoint_gap: tenant, metering point, participant, gap from, gap to. */
case class GapRow(tenant: String, meteringPoint: String, participantId: String, from: java.sql.Date, to: java.sql.Date)

object SupplyGaps {
  /** The gaps of the rows that belong to the metering point, ascending by from. */
  def of(rows: Seq[GapRow], tenant: String, participantId: String, meteringPoint: String): Seq[SupplyGap] =
    rows
      .filter(r => r.tenant == tenant && r.participantId == participantId && r.meteringPoint == meteringPoint)
      .map(r => SupplyGap(r.from.toLocalDate, r.to.toLocalDate))
      .sortBy(_.from)(Ordering.by[LocalDate, Long](_.toEpochDay))

  /** The meters, each with its gaps from the rows (grouped once, not searched per meter). */
  def attach(meters: Seq[EegMeteringPoint], rows: Seq[GapRow]): Seq[EegMeteringPoint] = {
    val byMeter = rows.groupBy(r => (r.tenant, r.participantId, r.meteringPoint))
    meters.map(m => m.copy(gaps = of(byMeter.getOrElse((m.tenant, m.participantId, m.meteringPoint), Nil),
      m.tenant, m.participantId, m.meteringPoint)))
  }
}

trait GapsTable {
  this: Profile =>

  import profile.api._

  class Gaps(tag: Tag) extends Table[GapRow](tag, Some("base"), "meteringpoint_gap") {
    def tenant: Rep[String] = column[String]("tenant")
    def meteringPoint: Rep[String] = column[String]("metering_point_id")
    def participantId: Rep[String] = column[String]("participant_id")
    def gapFrom: Rep[java.sql.Date] = column[java.sql.Date]("gap_from")
    def gapTo: Rep[java.sql.Date] = column[java.sql.Date]("gap_to")

    def * : ProvenShape[GapRow] = (tenant, meteringPoint, participantId, gapFrom, gapTo) <> (GapRow.tupled, GapRow.unapply)
  }

  val gaps = TableQuery[Gaps]

  /** The gap rows of one participant of a tenant. */
  def gapsOfParticipant(tenant: String, participantId: String) =
    gaps.filter(g => g.tenant === tenant && g.participantId === participantId)
}
