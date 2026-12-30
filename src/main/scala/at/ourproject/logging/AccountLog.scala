package at.ourproject.logging

import org.slf4j.LoggerFactory

/**
 * One line per change to an account (decided 2026-12-30, platform#326): what was done, by whom and to whom, both as
 * Keycloak id. Keycloak itself only sees the technical account of this service. This is the one exception to "no user
 * in the log"; never a name, username or e-mail. The tenant comes from the request (`LogContext`).
 */
object AccountLog {
  val UserId = "user.id"
  val TargetId = "user.target.id"

  private val log = LoggerFactory.getLogger("at.ourproject.account")

  /** `action` is a fixed word such as `lock`; `by` and `target` are Keycloak ids. */
  def changed(action: String, by: String, target: String): Unit =
    log.atInfo()
      .addKeyValue("event.action", s"account.$action")
      .addKeyValue("event.outcome", "success")
      .addKeyValue(UserId, by)
      .addKeyValue(TargetId, target)
      .log("Account changed")
}
