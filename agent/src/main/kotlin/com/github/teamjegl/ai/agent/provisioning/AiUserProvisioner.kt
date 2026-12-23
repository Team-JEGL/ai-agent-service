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
 *
 * The resume worker leases one row at a time and finishes it before leasing the next. A lease lasts [rowLease],
 * longer than the worst case for one row (two steps, each a token request — possibly after waiting out another
 * caller's — plus one remote call, all under their timeouts), so no other instance takes the row mid-way.
 */
@Service
class AiUserProvisioner(
    private val store: ProvisioningStore,
    private val identity: IdentityClient,
    private val properties: AgentProperties,
    private val clock: Clock,
) {
    private val settings = properties.provisioning

    /** How long a resume worker owns a row. */
    val rowLease: Duration =
        properties.serviceClient.timeout
            .multipliedBy(TOKEN_WAITS)
            .plus(settings.timeout)
            .multipliedBy(STEPS)
            .plus(LEASE_MARGIN)

    /**
     * Starts or resumes provisioning for [request.key]. Returns the READY row or throws a [ProvisioningProblem].
     * A suspended key (repeated 403) is tried once more, so an operator can resume it after fixing the cause.
     */
    fun provision(request: ProvisioningRequest): AiUserProvisioning {
        val now = clock.instant()
        val row = store.claim(request, now, now.plus(rowLease))
        if (row.profile != request.profile) throw ProvisioningProblem.keyConflict()
        val result = advance(row)
        return when {
            result.status == ProvisioningStatus.READY -> result
            result.status == ProvisioningStatus.FAILED -> throw ProvisioningProblem.rejected()
            suspended(result) -> throw ProvisioningProblem.suspended()
            else -> throw ProvisioningProblem.incomplete(retryAfter(result))
        }
    }

    /** True for a pending key the resume worker no longer retries because the step kept getting 403. */
    fun suspended(row: AiUserProvisioning): Boolean =
        row.forbiddenStreak >= settings.forbiddenRetryLimit &&
            (row.status == ProvisioningStatus.ACCOUNT_PENDING || row.status == ProvisioningStatus.PROFILE_PENDING)

    fun get(key: String): AiUserProvisioning = store.find(key) ?: throw ProvisioningProblem.notFound()

    /** True when [userId] belongs to a provisioned AI user (account and ready profile). */
    fun isReady(userId: UUID): Boolean = store.isReady(userId)

    /**
     * Resumes up to `batchSize` due provisionings, leasing each row just before working on it. A row that fails
     * — even unexpectedly — is left to its lease or recorded retry, and the worker moves on to the next one.
     * Returns the number of rows leased.
     */
    @Scheduled(fixedDelayString = "\${ai.agent.provisioning.resume-delay-ms:15000}")
    fun resumeDue(): Int {
        var leased = 0
        while (leased < settings.batchSize) {
            val now = clock.instant()
            val key = store.leaseNext(now, now.plus(rowLease), settings.forbiddenRetryLimit) ?: break
            leased++
            resume(key)
        }
        return leased
    }

    // Only the exception type is logged: messages of driver or client errors may quote remote data.
    @Suppress("TooGenericExceptionCaught")
    private fun resume(key: String) {
        try {
            store.find(key)?.let(::advance)
        } catch (failure: RuntimeException) {
            logger.error("AI user provisioning resume failed: key={} error={}", key, failure.javaClass.name)
        }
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
                is StepResult.Retry -> retry(row, step, now)
                is StepResult.Rejected -> store.fail(row.key, step.code, now)
            }
            if (step !is StepResult.Done) log(row, step)
            row = store.find(row.key) ?: error("provisioning row vanished")
            if (step !is StepResult.Done) break
        }
        return row
    }

    private fun retry(
        row: AiUserProvisioning,
        step: StepResult.Retry,
        now: Instant,
    ) {
        val streak =
            when (step.streak) {
                ForbiddenStreak.RESET -> 0
                ForbiddenStreak.KEEP -> row.forbiddenStreak
                ForbiddenStreak.INCREMENT -> row.forbiddenStreak + 1
            }
        store.retryLater(row.key, step.code, now.plus(backoff(row.attempts)), streak, now)
        if (step.streak == ForbiddenStreak.INCREMENT && streak == settings.forbiddenRetryLimit) {
            // Alert: a scope or client registration problem. Retries stop until an operator repeats the request.
            logger.error(
                "AI user provisioning suspended after repeated 403: key={} step={} code={} forbiddenStreak={}",
                row.key,
                row.status,
                step.code,
                streak,
            )
        }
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
        if (step is StepResult.Rejected && row.status == ProvisioningStatus.PROFILE_PENDING) {
            // Alert: auth-service keeps an active AI account that has no profile. See README for the cleanup steps.
            logger.error(
                "AI user provisioning failed after the account was created; account has no profile: key={} accountId={} code={}",
                row.key,
                row.accountId,
                code,
            )
            return
        }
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

        /** A token request may first wait out another caller's request for the same audience. */
        const val TOKEN_WAITS = 2L

        /** Account step, then profile step. */
        const val STEPS = 2L
        val LEASE_MARGIN: Duration = Duration.ofSeconds(30)
    }
}
