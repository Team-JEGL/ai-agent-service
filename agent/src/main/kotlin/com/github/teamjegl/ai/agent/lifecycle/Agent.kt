package com.github.teamjegl.ai.agent.lifecycle

import com.github.teamjegl.ai.shared.ProblemException
import java.time.Instant
import java.util.UUID

enum class AgentStatus { ACTIVE, OFFLINE }

/** One AI agent: a real platform user bound to an approved configuration version and activity period. */
data class Agent(
    val id: UUID,
    val userId: UUID,
    val configVersion: Int,
    val status: AgentStatus,
    val activeFrom: Instant,
    val activeUntil: Instant,
    val killSwitchEngaged: Boolean,
    val killSwitchReason: String?,
    val killSwitchGeneration: Long = 0,
    val version: Long,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    /** UTC half-open activity interval: start included, end excluded. */
    fun inPeriod(now: Instant): Boolean = !now.isBefore(activeFrom) && now.isBefore(activeUntil)
}

class AgentProblem(
    status: Int,
    code: String,
) : ProblemException(status, code) {
    companion object {
        fun notFound() = AgentProblem(404, "RESOURCE_NOT_FOUND")

        fun exists() = AgentProblem(409, "AI_AGENT_ALREADY_EXISTS")

        fun userNotProvisioned() = AgentProblem(409, "AI_USER_NOT_PROVISIONED")

        fun ended() = AgentProblem(409, "AI_AGENT_PERIOD_ENDED")

        fun staleConfig() = AgentProblem(409, "AI_AGENT_CONFIG_VERSION_STALE")

        fun killSwitchNotEngaged() = AgentProblem(409, "KILL_SWITCH_NOT_ENGAGED")

        fun selfApprovalForbidden() = AgentProblem(403, "KILL_SWITCH_SELF_APPROVAL_FORBIDDEN")

        fun approvalInvalid() = AgentProblem(409, "KILL_SWITCH_APPROVAL_INVALID")
    }
}
