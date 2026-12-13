package at.ourproject.dao

import slick.jdbc.JdbcBackend.Database
import slick.jdbc.JdbcProfile

import scala.concurrent.{ExecutionContext, Future}

case class EegMeteringPoint (tenant: String, meteringPoint: String, direction: String,
                             status: String, consentId: Option[String], participantId: String,
                             processState: String, activeSince: Option[java.sql.Date], inactiveSince: Option[java.sql.Date],
                             gaps: Seq[SupplyGap] = Nil)

trait EegMeteringPointRepositoryComponent {
  def getMeteringPoint(tenant: String, participantId: String, meteringPoint: String): Future[Option[EegMeteringPoint]]
}

object MetersRepository {
  def apply(db: Db)(implicit ec: ExecutionContext) = new MetersRepository(db.db, db.profile)
}

class MetersRepository(db: Database, p: JdbcProfile)(implicit ec: ExecutionContext) extends EegMeteringPointRepositoryComponent with MetersTable with GapsTable with Profile {
  override val profile: JdbcProfile = p

  import profile.api._

  override def getMeteringPoint(tenant: String, participantId: String, meteringPoint: String): Future[Option[EegMeteringPoint]] =
    db.run(meters
      .filter(_.tenant === tenant)
      .filter(_.participantId === participantId)
      .filter(_.meteringPoint ===meteringPoint)
      .result.headOption).flatMap {
      case Some(m) =>
        SupplyGaps.orNoneIfTableMissing(db.run(gapsOfParticipant(tenant, participantId).filter(_.meteringPoint === meteringPoint).result))
          .map(rows => Some(m.copy(gaps = SupplyGaps.of(rows, tenant, participantId, meteringPoint))))
      case None => Future.successful(None)
    }
}