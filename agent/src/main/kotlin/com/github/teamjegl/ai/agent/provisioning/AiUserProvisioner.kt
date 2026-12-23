package com.github.teamjegl.ai.agent.provisioning

import com.github.teamjegl.ai.agent.AgentProperties
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * AMC-U1: provisions an AI user as an auth-service `AI_AGENT` account and then a user-service AI profile.
 *
 * Both remote APIs are idempotent on the same input (auth on `provisioningKey`, user on
 * `approvedConfigVersion` + fields), and each finished step is committed before the next starts. A failed step
 * is recorded and resumed later from that step, either by repeating the request with the same key or by
 * [resumeDue]. No database transaction is held across remote calls.
 */
@Service
class AiUserProvisioner(
    private val store: ProvisioningStore,
    private val identity: IdentityClient,
    private val properties: AgentProperties,
    private val clock: Clock,
) {
    private val settings = properties.provisioning

    /** Starts or resumes provisioning for [request.key]. Returns the READY row or throws a [ProvisioningProblem]. */
    fun provision(request: ProvisioningRequest): AiUserProvisioning {
        val row = store.claim(request, clock.instant())
        if (row.profile != request.profile) throw ProvisioningProblem.keyConflict()
        val result = advance(row)
        return when (result.status) {
            ProvisioningStatus.READY -> result
            ProvisioningStatus.FAILED -> throw ProvisioningProblem.rejected()
            else -> throw ProvisioningProblem.incomplete(retryAfter(result))
        }
    }

    fun get(key: String): AiUserProvisioning = store.find(key) ?: throw ProvisioningProblem.notFound()

    /** True when [userId] belongs to a provisioned AI user (account and ready profile). */
    fun isReady(userId: UUID): Boolean = store.isReady(userId)

    /** Resumes due incomplete provisionings in leased batches. */
    @Scheduled(fixedDelayString = "\${ai.agent.provisioning.resume-delay-ms:15000}")
    fun resumeDue(): Int {
        val now = clock.instant()
        val keys = store.leaseDue(now, now.plus(settings.timeout.multipliedBy(LEASE_TIMEOUTS)), settings.batchSize)
        keys.forEach { key -> store.find(key)?.let(::advance) }
        return keys.size
    }

    private fun advance(start: AiUserProvisioning): AiUserProvisioning {
        var row = start
        while (row.status == ProvisioningStatus.ACCOUNT_PENDING || row.status == ProvisioningStatus.PROFILE_PENDING) {
            val step =
                if (row.status == ProvisioningStatus.ACCOUNT_PENDING) {
                    identity.provisionAccount(row.key)
                } else {
                    identity.upsertProfile(requireNotNull(row.accountId), row.profile)
                }
            val now = clock.instant()
            when (step) {
                is StepResult.Done -> record(row, step.accountId, now)
                is StepResult.Retry -> store.retryLater(row.key, step.code, now.plus(backoff(row.attempts)), now)
                is StepResult.Rejected -> store.fail(row.key, step.code, now)
            }
            if (step !is StepResult.Done) log(row, step)
            row = store.find(row.key) ?: error("provisioning row vanished")
            if (step !is StepResult.Done) break
        }
        return row
    }

    private fun record(
        row: AiUserProvisioning,
        accountId: UUID,
        now: Instant,
    ) {
        if (row.status == ProvisioningStatus.PROFILE_PENDING) {
            store.ready(row.key, accountId, now)
        } else if (!store.accountProvisioned(row.key, accountId, now)) {
            // auth-service returned another account for the same key: never attach a profile to either.
            store.fail(row.key, "AUTH_ACCOUNT_MISMATCH", now)
        }
    }

    private fun log(
        row: AiUserProvisioning,
        step: StepResult,
    ) {
        val code = if (step is StepResult.Retry) step.code else (step as StepResult.Rejected).code
        logger.warn(
            "AI user provisioning step did not complete: key={} step={} outcome={} code={}",
            row.key,
            row.status,
            step.javaClass.simpleName,
            code,
        )
    }

    private fun backoff(attempts: Int): Duration {
        val factor = 1L shl attempts.coerceIn(0, MAX_SHIFT)
        return minOf(settings.retryBase.multipliedBy(factor), settings.retryMax)
    }

    private fun retryAfter(row: AiUserProvisioning): Long =
        Duration.between(clock.instant(), row.nextAttemptAt).toSeconds().coerceAtLeast(1)

    private companion object {
        val logger = LoggerFactory.getLogger(AiUserProvisioner::class.java)
        const val MAX_SHIFT = 16
        const val LEASE_TIMEOUTS = 3L
    }
}
