package com.github.teamjegl.ai.agent.task

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.agent.lifecycle.Agent
import com.github.teamjegl.ai.agent.lifecycle.AgentProblem
import com.github.teamjegl.ai.agent.lifecycle.AgentStatus
import com.github.teamjegl.ai.agent.lifecycle.AgentStore
import com.github.teamjegl.ai.agent.lifecycle.KillSwitch
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

data class Task(
    val id: UUID,
    val agentId: UUID,
    val featureKey: String,
    val createdAt: Instant,
    val deadline: Instant,
)

/** Authoritative execution permit returned to the Gateway for pre-execution fence verification. */
data class InferencePermit(
    val taskId: UUID,
    val agentId: UUID,
    val featureKey: String,
    val deadline: Instant,
    val activeUntil: Instant,
    val permitExpiresAt: Instant,
    val agentVersion: Long,
    val agentKillSwitchGeneration: Long,
    val globalKillSwitchGeneration: Long,
)

/**
 * Minimal execution-task registry for the Gateway permission check. Scheduling, queues and action
 * decisions are later work (AMC-U1/U2).
 */
@Service
class TaskService(
    private val jdbc: JdbcClient,
    private val agents: AgentStore,
    private val properties: AgentProperties,
    private val clock: Clock,
) {
    private val ids = UuidV7Generator()

    /** Verifies that [agentId] is active, inside its activity period, and not stopped by a Kill Switch. */
    fun requireRunnable(agentId: UUID) {
        val now = clock.instant()
        val agent = agents.find(agentId) ?: throw AgentProblem.notFound()
        if (!mayRun(agent, agents.globalKillSwitch(), now)) throw notPermitted()
    }

    /** Opens a task for an agent that may run now. */
    fun open(
        agentId: UUID,
        featureKey: String,
    ): Task {
        val now = clock.instant()
        val agent = agents.find(agentId) ?: throw AgentProblem.notFound()
        if (!mayRun(agent, agents.globalKillSwitch(), now)) throw notPermitted()
        val task = Task(ids.next(), agentId, featureKey, now, now + properties.task.ttl)
        jdbc
            .sql(
                """
                INSERT INTO ai_task (id, agent_id, feature_key, created_at, deadline)
                VALUES (:id, :agent, :feature, :at, :deadline)
                """.trimIndent(),
            ).param("id", task.id)
            .param("agent", agentId)
            .param("feature", featureKey)
            .param("at", now.atOffset(ZoneOffset.UTC))
            .param("deadline", task.deadline.atOffset(ZoneOffset.UTC))
            .update()
        return task
    }

    /**
     * Checks, at call time, the authoritative agent state and current time: ACTIVE, inside the period,
     * no agent or global Kill Switch, task not past its deadline, same feature.
     */
    fun permit(
        taskId: UUID,
        featureKey: String,
    ): InferencePermit {
        val now = clock.instant()
        val task = find(taskId) ?: throw AgentProblem.notFound()
        val agent = agents.find(task.agentId) ?: throw AgentProblem.notFound()
        val globalSwitch = agents.globalKillSwitch()
        if (task.featureKey != featureKey || !now.isBefore(task.deadline) || !mayRun(agent, globalSwitch, now)) {
            throw notPermitted()
        }
        val effectiveDeadline = minOf(task.deadline, agent.activeUntil)
        val permitExpiresAt = minOf(now + properties.task.permitTtl, effectiveDeadline)
        return InferencePermit(
            taskId = task.id,
            agentId = task.agentId,
            featureKey = task.featureKey,
            deadline = effectiveDeadline,
            activeUntil = agent.activeUntil,
            permitExpiresAt = permitExpiresAt,
            agentVersion = agent.version,
            agentKillSwitchGeneration = agent.killSwitchGeneration,
            globalKillSwitchGeneration = globalSwitch.generation,
        )
    }

    private fun mayRun(
        agent: Agent,
        globalSwitch: KillSwitch,
        now: Instant,
    ) = agent.status == AgentStatus.ACTIVE && agent.inPeriod(now) && !agent.killSwitchEngaged && !globalSwitch.engaged

    private fun find(id: UUID): Task? =
        jdbc
            .sql("SELECT id, agent_id, feature_key, created_at, deadline FROM ai_task WHERE id = :id")
            .param("id", id)
            .query { row, _ ->
                Task(
                    row.getObject("id", UUID::class.java),
                    row.getObject("agent_id", UUID::class.java),
                    row.getString("feature_key"),
                    row.getTimestamp("created_at").toInstant(),
                    row.getTimestamp("deadline").toInstant(),
                )
            }.optional()
            .orElse(null)

    private fun notPermitted() = ProblemException(409, "AI_TASK_NOT_PERMITTED")
}
