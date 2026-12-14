package com.github.teamjegl.ai.gateway.task

import com.github.teamjegl.ai.shared.Caller
import java.time.Instant
import java.util.UUID

/** The server-side context of a task the caller may run inference for. */
data class TaskContext(
    val taskId: UUID,
    val agentId: UUID,
    val featureKey: String,
    val deadline: Instant?,
    val activeUntil: Instant? = null,
    val permitExpiresAt: Instant? = null,
    val agentVersion: Long? = null,
    val agentKillSwitchGeneration: Long? = null,
    val globalKillSwitchGeneration: Long? = null,
)

sealed interface TaskDecision {
    data class Allowed(
        val context: TaskContext,
    ) : TaskDecision

    /** Unknown task, feature mismatch, inactive or stopped agent. */
    data class Denied(
        val reason: String,
    ) : TaskDecision

    /** The execution policy could not be checked. The call is blocked with 503. */
    data object Unavailable : TaskDecision
}

/** Port that checks the caller and the request against the task owner's execution policy. */
fun interface TaskContextResolver {
    fun resolve(
        caller: Caller,
        taskId: UUID,
        featureKey: String,
    ): TaskDecision
}
