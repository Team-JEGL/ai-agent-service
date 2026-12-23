package com.github.teamjegl.ai.agent.provisioning

import com.github.teamjegl.ai.shared.ProblemException
import java.time.Instant
import java.util.UUID

/** Provisioning steps. ACCOUNT_PENDING → PROFILE_PENDING → READY; FAILED is terminal for the key. */
enum class ProvisioningStatus { ACCOUNT_PENDING, PROFILE_PENDING, READY, FAILED }

/** The remote step a FAILED key ended in. [PROFILE] leaves an auth-service AI account without a profile. */
enum class ProvisioningStep { ACCOUNT, PROFILE }

/** The approved profile an AI user is provisioned with (user-service `AiProfileUpsertRequest` subset). */
data class AiProfileSpec(
    val approvedConfigVersion: Long,
    val nickname: String,
    val bio: String?,
)

/** A provisioning request. [key] is the auth-service `provisioningKey` and the resume handle. */
data class ProvisioningRequest(
    val key: String,
    val profile: AiProfileSpec,
)

/** Persistent progress of one AMC-U1 provisioning. [accountId] is the AI user's id once auth-service issued it. */
data class AiUserProvisioning(
    val key: String,
    val profile: AiProfileSpec,
    val status: ProvisioningStatus,
    val accountId: UUID?,
    val attempts: Int,
    val lastErrorCode: String?,
    val forbiddenStreak: Int,
    val failedStep: ProvisioningStep?,
    val nextAttemptAt: Instant,
    /** Until when a caller (resume worker or admin request) works on the row; null when nobody does. */
    val leasedUntil: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val readyAt: Instant?,
)

class ProvisioningProblem(
    status: Int,
    code: String,
    retryAfterSeconds: Long? = null,
) : ProblemException(status, code, retryAfterSeconds = retryAfterSeconds) {
    companion object {
        fun notFound() = ProvisioningProblem(404, "RESOURCE_NOT_FOUND")

        /** The same key was already used with a different profile. */
        fun keyConflict() = ProvisioningProblem(409, "AI_PROVISIONING_KEY_CONFLICT")

        /** A remote service refused the request permanently; the key cannot complete. */
        fun rejected() = ProvisioningProblem(409, "AI_PROVISIONING_REJECTED")

        /** A step could not complete now. Retrying with the same key resumes from the recorded step. */
        fun incomplete(retryAfterSeconds: Long) = ProvisioningProblem(503, "AI_PROVISIONING_INCOMPLETE", retryAfterSeconds)

        /** Another caller is working on the same key right now. Retrying after `Retry-After` sees its outcome. */
        fun inProgress(retryAfterSeconds: Long) = ProvisioningProblem(503, "AI_PROVISIONING_IN_PROGRESS", retryAfterSeconds)

        /**
         * The step keeps getting 403 (a scope or client registration problem). Automatic retries stopped; once
         * the registration is fixed, repeating the same request resumes the key.
         */
        fun suspended() = ProvisioningProblem(503, "AI_PROVISIONING_SUSPENDED")
    }
}
