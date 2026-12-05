package at.ourproject.dao

import at.ourproject.dao.SettlementIntervalType.SettlementIntervalType
import slick.ast.BaseTypedType
import slick.jdbc.JdbcType
import slick.lifted.ProvenShape

trait EegTable { this: Profile =>

  import profile.api._

  implicit def settlementIntervalMapping: JdbcType[SettlementIntervalType] with BaseTypedType[SettlementIntervalType] =
    MappedColumnType.base[SettlementIntervalType, String](
      settlementIntervalEnu => settlementIntervalEnu.toString,
      settlementIntervalStr => SettlementIntervalType.withName(settlementIntervalStr)
    )

  class Eegs(tag: Tag) extends Table[Eeg](tag, Some("base"), "eeg") {
    def tenant: Rep[String] = column[String]("tenant", O.PrimaryKey)
    def name: Rep[String] = column[String]("name")
    def description: Rep[Option[String]] = column[Option[String]]("description")
    def area: Rep[String] = column[String]("area")
    def legal: Rep[String] = column[String]("legal")
    def gridOperatorCode: Rep[String] = column[String]("gridoperator_code")
    // the name, despite the field name: `gridOperatorId` is the JSON field eegfaktura-admin reads
    def gridOperatorId: Rep[String] = column[String]("gridoperator_name")
    def contactPerson: Rep[Option[String]] = column[Option[String]]("contactPerson")
    def allocationMode: Rep[String] = column[String]("allocationMode")
    def online: Rep[Boolean] = column[Boolean]("online")
    def settlementInterval: Rep[SettlementIntervalType] = column[SettlementIntervalType]("settlementInterval")

    def * : ProvenShape[Eeg] = (tenant.?, name, description, area, legal, gridOperatorCode, gridOperatorId, contactPerson, allocationMode, online, settlementInterval) <> (Eeg.tupled, Eeg.unapply)
  }

  val eegs = TableQuery[Eegs]
}
