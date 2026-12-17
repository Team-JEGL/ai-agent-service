package com.github.teamjegl.ai.agent.lifecycle

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Global or agent Kill Switch state. */
data class KillSwitch(
    val engaged: Boolean,
    val reasonCode: String?,
    val generation: Long,
    val changedBy: UUID?,
    val changedAt: Instant?,
)

@Repository
class AgentStore(
    private val jdbc: JdbcClient,
) {
    fun insert(agent: Agent): Boolean =
        jdbc
            .sql(
                """
                INSERT INTO ai_agent (id, user_id, config_version, status, active_from, active_until, version,
                    created_at, updated_at)
                VALUES (:id, :user, :config, :status, :from, :until, :version, :at, :at)
                ON CONFLICT (user_id) DO NOTHING
                """.trimIndent(),
            ).param("id", agent.id)
            .param("user", agent.userId)
            .param("config", agent.configVersion)
            .param("status", agent.status.name)
            .param("from", agent.activeFrom.utc())
            .param("until", agent.activeUntil.utc())
            .param("version", agent.version)
            .param("at", agent.createdAt.utc())
            .update() == 1

    fun find(
        id: UUID,
        lock: Boolean = false,
    ): Agent? =
        jdbc
            .sql("SELECT * FROM ai_agent WHERE id = :id" + if (lock) " FOR UPDATE" else "")
            .param("id", id)
            .query { row, _ -> row.agent() }
            .optional()
            .orElse(null)

    /** Active agents whose period ended, locked and skipped by concurrent workers. */
    fun expiredActive(
        now: Instant,
        limit: Int,
    ): List<Agent> =
        jdbc
            .sql(
                """
                SELECT * FROM ai_agent WHERE status = 'ACTIVE' AND active_until <= :now
                ORDER BY active_until LIMIT :limit FOR UPDATE SKIP LOCKED
                """.trimIndent(),
            ).param("now", now.utc())
            .param("limit", limit)
            .query { row, _ -> row.agent() }
            .list()

    fun update(agent: Agent) {
        jdbc
            .sql(
                """
                UPDATE ai_agent SET config_version = :config, status = :status, active_from = :from,
                    active_until = :until, version = :version, updated_at = :at
                WHERE id = :id
                """.trimIndent(),
            ).param("id", agent.id)
            .param("config", agent.configVersion)
            .param("status", agent.status.name)
            .param("from", agent.activeFrom.utc())
            .param("until", agent.activeUntil.utc())
            .param("version", agent.version)
            .param("at", agent.updatedAt.utc())
            .update()
    }

    fun setAgentKillSwitch(
        id: UUID,
        switch: KillSwitch,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE ai_agent SET kill_switch_engaged = :engaged, kill_switch_reason = :reason,
                    kill_switch_generation = :generation, kill_switch_changed_by = :by,
                    kill_switch_changed_at = :at, updated_at = :at
                WHERE id = :id
                """.trimIndent(),
            ).param("id", id)
            .switch(switch)
            .update() == 1

    fun globalKillSwitch(lock: Boolean = false): KillSwitch =
        jdbc
            .sql("SELECT engaged, reason, generation, changed_by, changed_at FROM ai_kill_switch" + if (lock) " FOR UPDATE" else "")
            .query { row, _ ->
                KillSwitch(
                    engaged = row.getBoolean("engaged"),
                    reasonCode = row.getString("reason"),
                    generation = row.getLong("generation"),
                    changedBy = row.getObject("changed_by", UUID::class.java),
                    changedAt = row.getTimestamp("changed_at")?.toInstant(),
                )
            }.single()

    fun setGlobalKillSwitch(switch: KillSwitch) {
        jdbc
            .sql(
                """
                UPDATE ai_kill_switch SET engaged = :engaged, reason = :reason,
                    generation = :generation, changed_by = :by, changed_at = :at
                """.trimIndent(),
            ).switch(switch)
            .update()
    }

    private fun JdbcClient.StatementSpec.switch(switch: KillSwitch) =
        param("engaged", switch.engaged)
            .param("reason", switch.reasonCode)
            .param("generation", switch.generation)
            .param("by", switch.changedBy)
            .param("at", switch.changedAt?.utc())

    private fun ResultSet.agent() =
        Agent(
            id = getObject("id", UUID::class.java),
            userId = getObject("user_id", UUID::class.java),
            configVersion = getInt("config_version"),
            status = AgentStatus.valueOf(getString("status")),
            activeFrom = getTimestamp("active_from").toInstant(),
            activeUntil = getTimestamp("active_until").toInstant(),
            killSwitchEngaged = getBoolean("kill_switch_engaged"),
            killSwitchReason = getString("kill_switch_reason"),
            killSwitchGeneration = getLong("kill_switch_generation"),
            version = getLong("version"),
            createdAt = getTimestamp("created_at").toInstant(),
            updatedAt = getTimestamp("updated_at").toInstant(),
        )

    private fun Instant.utc() = atOffset(ZoneOffset.UTC)
}
