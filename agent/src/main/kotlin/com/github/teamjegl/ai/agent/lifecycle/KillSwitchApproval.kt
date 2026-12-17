package com.github.teamjegl.ai.agent.lifecycle

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

enum class KillSwitchScope { GLOBAL, AGENT }

enum class ReleaseApprovalStatus { PENDING, APPROVED, CONSUMED, REVOKED }

/** Server-side V41-C2 reason code allowlists. Free-form user text is never accepted or audited. */
object KillSwitchReasons {
    val STOP: Set<String> =
        setOf(
            "INCIDENT",
            "ABUSE_REPORT",
            "POLICY_VIOLATION",
            "COST_ANOMALY",
            "EMERGENCY_MAINTENANCE",
            "SECURITY_CONCERN",
        )

    val RESUME: Set<String> =
        setOf(
            "INCIDENT_RESOLVED",
            "FALSE_POSITIVE",
            "MAINTENANCE_COMPLETE",
            "POLICY_UPDATED",
            "RISK_MITIGATED",
        )
}

/** Single-use Kill Switch release approval bound to one scope, generation and reasonCode. */
data class KillSwitchReleaseApproval(
    val id: UUID,
    val scopeType: KillSwitchScope,
    val agentId: UUID?,
    val generation: Long,
    val reasonCode: String,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val approvedBy: UUID? = null,
    val approvedAt: Instant? = null,
    val status: ReleaseApprovalStatus = ReleaseApprovalStatus.PENDING,
    val consumedBy: UUID? = null,
    val consumedAt: Instant? = null,
)

@Repository
class KillSwitchApprovalStore(
    private val jdbc: JdbcClient,
) {
    fun insert(approval: KillSwitchReleaseApproval) {
        jdbc
            .sql(
                """
                INSERT INTO ai_kill_switch_release_approval (
                    id, scope_type, agent_id, generation, reason_code,
                    requested_by, requested_at, status
                ) VALUES (
                    :id, :scopeType, :agentId, :generation, :reasonCode,
                    :requestedBy, :requestedAt, :status
                )
                """.trimIndent(),
            ).param("id", approval.id)
            .param("scopeType", approval.scopeType.name)
            .param("agentId", approval.agentId)
            .param("generation", approval.generation)
            .param("reasonCode", approval.reasonCode)
            .param("requestedBy", approval.requestedBy)
            .param("requestedAt", approval.requestedAt.utc())
            .param("status", approval.status.name)
            .update()
    }

    fun find(
        id: UUID,
        lock: Boolean = false,
    ): KillSwitchReleaseApproval? =
        jdbc
            .sql("SELECT * FROM ai_kill_switch_release_approval WHERE id = :id" + if (lock) " FOR UPDATE" else "")
            .param("id", id)
            .query { row, _ -> row.approval() }
            .optional()
            .orElse(null)

    fun approve(
        id: UUID,
        approvedBy: UUID,
        approvedAt: Instant,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE ai_kill_switch_release_approval
                SET status = 'APPROVED', approved_by = :approvedBy, approved_at = :approvedAt
                WHERE id = :id AND status = 'PENDING'
                """.trimIndent(),
            ).param("id", id)
            .param("approvedBy", approvedBy)
            .param("approvedAt", approvedAt.utc())
            .update() == 1

    fun consume(
        id: UUID,
        consumedBy: UUID,
        consumedAt: Instant,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE ai_kill_switch_release_approval
                SET status = 'CONSUMED', consumed_by = :consumedBy, consumed_at = :consumedAt
                WHERE id = :id AND status = 'APPROVED'
                """.trimIndent(),
            ).param("id", id)
            .param("consumedBy", consumedBy)
            .param("consumedAt", consumedAt.utc())
            .update() == 1

    fun revokeOpen(
        scope: KillSwitchScope,
        agentId: UUID?,
    ): Int =
        if (scope == KillSwitchScope.GLOBAL) {
            jdbc
                .sql(
                    """
                    UPDATE ai_kill_switch_release_approval
                    SET status = 'REVOKED'
                    WHERE scope_type = 'GLOBAL' AND agent_id IS NULL AND status IN ('PENDING', 'APPROVED')
                    """.trimIndent(),
                ).update()
        } else {
            jdbc
                .sql(
                    """
                    UPDATE ai_kill_switch_release_approval
                    SET status = 'REVOKED'
                    WHERE scope_type = 'AGENT' AND agent_id = :agentId AND status IN ('PENDING', 'APPROVED')
                    """.trimIndent(),
                ).param("agentId", agentId)
                .update()
        }

    private fun ResultSet.approval() =
        KillSwitchReleaseApproval(
            id = getObject("id", UUID::class.java),
            scopeType = KillSwitchScope.valueOf(getString("scope_type")),
            agentId = getObject("agent_id", UUID::class.java),
            generation = getLong("generation"),
            reasonCode = getString("reason_code"),
            requestedBy = getObject("requested_by", UUID::class.java),
            requestedAt = getTimestamp("requested_at").toInstant(),
            approvedBy = getObject("approved_by", UUID::class.java),
            approvedAt = getTimestamp("approved_at")?.toInstant(),
            status = ReleaseApprovalStatus.valueOf(getString("status")),
            consumedBy = getObject("consumed_by", UUID::class.java),
            consumedAt = getTimestamp("consumed_at")?.toInstant(),
        )

    private fun Instant.utc() = atOffset(ZoneOffset.UTC)
}
