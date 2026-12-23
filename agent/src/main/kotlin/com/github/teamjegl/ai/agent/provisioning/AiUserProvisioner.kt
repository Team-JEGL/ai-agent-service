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
 * Whoever works on a key — the resume worker or an admin request, including a repeated one — first takes the row's
 * lease, renews it before each remote step and records every outcome only while still holding it (see
 * [ProvisioningStore]). A repeated request for a key someone else is working on gets 503
 * `AI_PROVISIONING_IN_PROGRESS` without calling anything, so one key is never processed twice at once.
 */
@Service
class AiUserProvisioner(
    private val store: ProvisioningStore,
    private val identity: IdentityClient,
    private val properties: AgentProperties,
    private val clock: Clock,
) {
    private val settings = properties.provisioning

    /**
     * How long a lease lasts after it is taken or renewed. It is renewed right before each remote step, so it must
     * outlast everything from that renewal until the step's outcome is written:
     *
     * - the renewal's own wait for a database connection: the expiry is computed before the statement runs
     *   (`db-wait`, the Hikari connection timeout);
     * - the service token: possibly waiting out another caller's request for the same audience, then its own
     *   (2 × `service-client.timeout`; each is a whole-exchange deadline enforced by `BoundedHttp`);
     * - the remote call (`provisioning.timeout`, also a whole-exchange deadline);
     * - the wait for a connection to write the outcome (`db-wait` again);
     * - other instances judging the expiry by clocks that may run ahead of this one (`clock-skew`);
     * - [LEASE_MARGIN] for statement execution, GC pauses and scheduling.
     *
     * With the defaults that is 30 + 10 + 5 + 30 + 5 + 10 = 90 s. Overrunning it is still safe for the stored
     * state — every write requires the lease — but could repeat an (idempotent) remote call.
     */
    val rowLease: Duration =
        settings.dbWait
            .multipliedBy(DB_WAITS)
            .plus(properties.serviceClient.timeout.multipliedBy(TOKEN_WAITS))
            .plus(settings.timeout)
            .plus(settings.clockSkew)
            .plus(LEASE_MARGIN)

    /**
     * Starts or resumes provisioning for [request.key]. Returns the READY row or throws a [ProvisioningProblem].
     * A suspended key (repeated 403) or one waiting for its next retry is tried once more right away, so an operator
     * can resume it after fixing the cause; a key someone else is working on is not touched.
     */
    fun provision(request: ProvisioningRequest): AiUserProvisioning {
        val now = clock.instant()
        val token = UUID.randomUUID()
        val claim = store.claim(request, token, now, now.plus(rowLease))
        val row = claim.row
        if (row.profile != request.profile) throw ProvisioningProblem.keyConflict()
        // Not leased: READY, FAILED, or someone else is working on it — answered as stored, without remote calls.
        val result = if (claim.leased) workOrRelease(row, token) else row
        return result.takeIf { it.status == ProvisioningStatus.READY } ?: throw problem(result)
    }

    /**
     * Works on a key for an admin request and returns the row as stored afterwards. After an unexpected error the
     * lease is given up at once, so the operator can repeat the request without waiting for it to expire. Only the
     * exception type of a failed release is logged.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun workOrRelease(
        row: AiUserProvisioning,
        token: UUID,
    ): AiUserProvisioning =
        try {
            advance(row, token)
            store.find(row.key) ?: error("provisioning row vanished")
        } catch (failure: RuntimeException) {
            try {
                store.release(row.key, token)
            } catch (release: RuntimeException) {
                logger.warn("AI user provisioning lease not released: key={} error={}", row.key, release.javaClass.name)
            }
            throw failure
        }

    /** Why a key is not READY after a request. */
    private fun problem(row: AiUserProvisioning): ProvisioningProblem {
        fun secondsUntil(at: Instant): Long = Duration.between(clock.instant(), at).toSeconds().coerceAtLeast(1)
        return when {
            row.status == ProvisioningStatus.FAILED -> ProvisioningProblem.rejected()
            row.leasedUntil != null -> ProvisioningProblem.inProgress(secondsUntil(row.leasedUntil))
            suspended(row) -> ProvisioningProblem.suspended()
            else -> ProvisioningProblem.incomplete(secondsUntil(row.nextAttemptAt))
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
     * — even unexpectedly — is left to its recorded retry or its lease, and the worker moves on to the next one.
     * Returns the number of rows leased.
     */
    @Scheduled(fixedDelayString = "\${ai.agent.provisioning.resume-delay-ms:15000}")
    fun resumeDue(): Int {
        var leased = 0
        while (leased < settings.batchSize) {
            val now = clock.instant()
            val token = UUID.randomUUID()
            val key = store.leaseNext(token, now, now.plus(rowLease), settings.forbiddenRetryLimit) ?: break
            leased++
            resume(key, token)
        }
        return leased
    }

    // Only the exception type is logged: messages of driver or client errors may quote remote data.
    @Suppress("TooGenericExceptionCaught")
    private fun resume(
        key: String,
        token: UUID,
    ) {
        try {
            store.find(key)?.let { advance(it, token) }
        } catch (failure: RuntimeException) {
            logger.error("AI user provisioning resume failed: key={} error={}", key, failure.javaClass.name)
        }
    }

    /**
     * Runs the pending steps of [start] under the lease [token]. The lease ends with the last recorded outcome.
     * After an unexpected error the resume worker keeps it until it expires, so the same row is not retried at once
     * in a loop; an admin request gives it up (see [workOrRelease]).
     */
    private fun advance(
        start: AiUserProvisioning,
        token: UUID,
    ) {
        var row = start
        while (row.status == ProvisioningStatus.ACCOUNT_PENDING || row.status == ProvisioningStatus.PROFILE_PENDING) {
            // Taken over after the lease ran out: the new owner continues, this caller must not call again.
            if (!store.renew(row.key, token, clock.instant().plus(rowLease))) return
            val step =
                if (row.status == ProvisioningStatus.ACCOUNT_PENDING) {
                    identity.provisionAccount(row.key, renewTokenOnForbidden(row))
                } else {
                    identity.upsertProfile(requireNotNull(row.accountId), row.profile, renewTokenOnForbidden(row))
                }
            val now = clock.instant()
            val recorded =
                when (step) {
                    is StepResult.Done -> record(row, token, step.accountId, now)
                    is StepResult.Retry -> retry(row, token, step, now)
                    is StepResult.Rejected -> store.fail(row.key, token, step.code, now)
                }
            if (!recorded) {
                // Another caller took the row over after this lease ran out; its progress stands.
                logger.warn("AI user provisioning lease lost before the outcome was recorded: key={} step={}", row.key, row.status)
                return
            }
            if (step !is StepResult.Done) return log(row, step)
            row = store.find(row.key) ?: error("provisioning row vanished")
        }
    }

    /**
     * Whether a 403 for this step should also drop the audience's service token. A 403 can be transient (a
     * resource server still loading its policy, a rolling deploy); dropping the token on the first one would make
     * every other key of that audience fail closed until the reissue interval passes. The token is dropped from
     * the 403 that leaves one automatic attempt before suspension, so that last attempt — and any operator resume
     * after it — carries a token minted with the current client registration.
     */
    private fun renewTokenOnForbidden(row: AiUserProvisioning): Boolean = row.forbiddenStreak + 2 >= settings.forbiddenRetryLimit

    private fun retry(
        row: AiUserProvisioning,
        token: UUID,
        step: StepResult.Retry,
        now: Instant,
    ): Boolean {
        val streak =
            when (step.streak) {
                ForbiddenStreak.RESET -> 0
                ForbiddenStreak.KEEP -> row.forbiddenStreak
                ForbiddenStreak.INCREMENT -> row.forbiddenStreak + 1
            }
        if (!store.retryLater(row.key, token, step.code, now.plus(backoff(row.attempts)), streak, now)) return false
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
        return true
    }

    private fun record(
        row: AiUserProvisioning,
        token: UUID,
        accountId: UUID,
        now: Instant,
    ): Boolean =
        if (row.status == ProvisioningStatus.PROFILE_PENDING) {
            store.ready(row.key, token, accountId, now)
        } else {
            store.accountProvisioned(row.key, token, accountId, now)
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

    private companion object {
        val logger = LoggerFactory.getLogger(AiUserProvisioner::class.java)
        const val MAX_SHIFT = 16

        /** A token request may first wait out another caller's request for the same audience. */
        const val TOKEN_WAITS = 2L

        /** Renewing the lease, then writing the step's outcome. */
        const val DB_WAITS = 2L
        val LEASE_MARGIN: Duration = Duration.ofSeconds(10)
    }
}
