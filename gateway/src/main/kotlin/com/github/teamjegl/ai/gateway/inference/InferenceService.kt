package com.github.teamjegl.ai.gateway.inference

import com.github.teamjegl.ai.gateway.GatewayProperties
import com.github.teamjegl.ai.gateway.audit.AuditEntry
import com.github.teamjegl.ai.gateway.audit.AuditOutcome
import com.github.teamjegl.ai.gateway.audit.InferenceAudit
import com.github.teamjegl.ai.gateway.provider.AiProvider
import com.github.teamjegl.ai.gateway.provider.ProviderOutcome
import com.github.teamjegl.ai.gateway.provider.ProviderRequest
import com.github.teamjegl.ai.gateway.quota.QuotaDecision
import com.github.teamjegl.ai.gateway.quota.QuotaGuard
import com.github.teamjegl.ai.gateway.quota.Slot
import com.github.teamjegl.ai.gateway.task.TaskContext
import com.github.teamjegl.ai.gateway.task.TaskContextResolver
import com.github.teamjegl.ai.gateway.task.TaskDecision
import com.github.teamjegl.ai.shared.Caller
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** A final HTTP response. Stored responses are replayed byte for byte. */
data class InferenceResponse(
    val status: Int,
    val body: String,
)

/** Where the request came from, for Problem bodies and audit. */
data class RequestMeta(
    val caller: Caller,
    val key: UUID,
    val traceId: String,
    val instance: String,
)

/**
 * `createAiInference`. Order: execution permission, idempotency, quota, provider within the deadline.
 * Rejections before the provider runs are not stored; provider results (success, invoked failure,
 * timeout) are stored and replayed for the key's retention period.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions")
class InferenceService(
    private val tasks: TaskContextResolver,
    private val keys: IdempotencyStore,
    private val quota: QuotaGuard,
    private val providers: List<AiProvider>,
    private val meter: UsageMeter,
    private val audit: InferenceAudit,
    private val properties: GatewayProperties,
    private val clock: Clock,
    private val mapper: ObjectMapper,
    private val executor: ExecutorService,
    private val transactions: TransactionTemplate,
) {
    private val ids = UuidV7Generator()

    fun infer(
        request: InferenceRequest,
        meta: RequestMeta,
    ): InferenceResponse {
        val context = authorize(request, meta)
        val ref = KeyRef(meta.caller.clientId, OPERATION, meta.key)
        val hash = request.hash()
        replayOrClaim(ref, hash, request, meta, context)?.let { return it }
        val started = clock.instant()
        val deadline = effectiveDeadline(started, context)
        val lease = Duration.between(started, deadline).coerceAtLeast(Duration.ZERO) + LEASE_MARGIN
        val slot =
            when (val decision = quota.acquire(context.agentId, meta.caller.clientId, request.featureKey, started, lease)) {
                is QuotaDecision.Granted -> {
                    decision.slot
                }

                is QuotaDecision.Rejected -> {
                    keys.release(ref)
                    reject(meta, request, context, AuditOutcome.QUOTA_REJECTED, decision.reason, 429)
                    throw ProblemException(429, "RATE_LIMITED", retryAfterSeconds = decision.retryAfterSeconds)
                }
            }
        try {
            return execute(request, meta, context, ref, slot, started)
        } finally {
            quota.release(slot)
        }
    }

    private fun authorize(
        request: InferenceRequest,
        meta: RequestMeta,
    ): TaskContext =
        when (val decision = tasks.resolve(meta.caller, request.taskId, request.featureKey)) {
            is TaskDecision.Allowed -> {
                decision.context
            }

            is TaskDecision.Denied -> {
                reject(meta, request, null, AuditOutcome.POLICY_REJECTED, decision.reason, 403)
                throw ProblemException(403, "AUTH_FORBIDDEN")
            }

            TaskDecision.Unavailable -> {
                reject(meta, request, null, AuditOutcome.DEPENDENCY_UNAVAILABLE, "EXECUTION_POLICY_UNAVAILABLE", 503)
                throw ProblemException(503, "DEPENDENCY_UNAVAILABLE", retryAfterSeconds = 1)
            }
        }

    private fun replayOrClaim(
        ref: KeyRef,
        hash: String,
        request: InferenceRequest,
        meta: RequestMeta,
        context: TaskContext,
    ): InferenceResponse? {
        repeat(CLAIM_ATTEMPTS) {
            val now = clock.instant()
            when (val existing = keys.find(ref, now)) {
                null -> {
                    if (keys.claim(ref, hash, now, properties.idempotency.retention)) return null
                }

                else -> {
                    return replay(existing, hash, request, meta, context)
                }
            }
        }
        throw ProblemException(409, "IDEMPOTENCY_REQUEST_IN_PROGRESS")
    }

    private fun replay(
        existing: KeyState,
        hash: String,
        request: InferenceRequest,
        meta: RequestMeta,
        context: TaskContext,
    ): InferenceResponse {
        if (existing.requestHash != hash) {
            reject(meta, request, context, AuditOutcome.IDEMPOTENCY_CONFLICT, "IDEMPOTENCY_KEY_MISMATCH", 422)
            throw ProblemException(422, "IDEMPOTENCY_KEY_MISMATCH")
        }
        return when (existing) {
            is KeyState.InProgress -> {
                reject(meta, request, context, AuditOutcome.IDEMPOTENCY_CONFLICT, "IDEMPOTENCY_REQUEST_IN_PROGRESS", 409)
                throw ProblemException(409, "IDEMPOTENCY_REQUEST_IN_PROGRESS")
            }

            is KeyState.Completed -> {
                reject(meta, request, context, AuditOutcome.REPLAYED, null, existing.status)
                InferenceResponse(existing.status, existing.body)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun execute(
        request: InferenceRequest,
        meta: RequestMeta,
        context: TaskContext,
        ref: KeyRef,
        slot: Slot,
        started: Instant,
    ): InferenceResponse {
        val provider = providers.firstOrNull { it.supports(request.modelId) }
        if (provider == null) {
            keys.release(ref)
            quota.refund(slot)
            throw ProblemException(400, Problems.VALIDATION_FAILED, listOf(FieldError("/modelId", "UNSUPPORTED_VALUE")))
        }
        val fresh = recheckPolicy(request, meta, context, ref, slot)
        val deadline = effectiveDeadline(started, fresh)
        val remaining = Duration.between(clock.instant(), deadline)
        if (remaining <= Duration.ZERO) {
            // Known not to have reached the provider: nothing is stored and the same key may run again.
            keys.release(ref)
            quota.refund(slot)
            reject(meta, request, fresh, AuditOutcome.TIMED_OUT, "DEADLINE_BEFORE_PROVIDER", 504)
            throw timeout()
        }
        val providerRequest = ProviderRequest(request.modelId, request.input, properties.inference.maxOutputTokens, deadline)
        val result = call(provider, providerRequest, remaining)
        val finished = clock.instant()
        return finish(provider, request, meta, fresh, ref, slot, result, started, finished)
    }

    private fun recheckPolicy(
        request: InferenceRequest,
        meta: RequestMeta,
        initial: TaskContext,
        ref: KeyRef,
        slot: Slot,
    ): TaskContext {
        val fresh =
            when (val decision = tasks.resolve(meta.caller, request.taskId, request.featureKey)) {
                is TaskDecision.Allowed -> {
                    decision.context
                }

                is TaskDecision.Denied -> {
                    keys.release(ref)
                    quota.refund(slot)
                    reject(meta, request, initial, AuditOutcome.POLICY_REJECTED, decision.reason, 403)
                    throw ProblemException(403, "AUTH_FORBIDDEN")
                }

                TaskDecision.Unavailable -> {
                    keys.release(ref)
                    quota.refund(slot)
                    reject(meta, request, initial, AuditOutcome.DEPENDENCY_UNAVAILABLE, "EXECUTION_POLICY_UNAVAILABLE", 503)
                    throw ProblemException(503, "DEPENDENCY_UNAVAILABLE", retryAfterSeconds = 1)
                }
            }
        val violation = fenceViolation(initial, fresh, clock.instant())
        if (violation != null) {
            keys.release(ref)
            quota.refund(slot)
            reject(meta, request, initial, AuditOutcome.POLICY_REJECTED, violation, 403)
            throw ProblemException(403, "AUTH_FORBIDDEN")
        }
        return fresh
    }

    private fun fenceViolation(
        initial: TaskContext,
        fresh: TaskContext,
        now: Instant,
    ): String? =
        when {
            fresh.agentId != initial.agentId ||
                fresh.agentVersion != initial.agentVersion ||
                fresh.agentKillSwitchGeneration != initial.agentKillSwitchGeneration ||
                fresh.globalKillSwitchGeneration != initial.globalKillSwitchGeneration -> "POLICY_CHANGED_BEFORE_EXECUTION"

            fresh.activeUntil != null && !now.isBefore(fresh.activeUntil) -> "ACTIVITY_PERIOD_ENDED"

            fresh.permitExpiresAt != null && !now.isBefore(fresh.permitExpiresAt) -> "PERMIT_EXPIRED"

            else -> null
        }

    private fun effectiveDeadline(
        started: Instant,
        context: TaskContext,
    ): Instant = listOfNotNull(started + properties.inference.timeout, context.deadline, context.activeUntil).min()

    @Suppress("LongParameterList")
    private fun finish(
        provider: AiProvider,
        request: InferenceRequest,
        meta: RequestMeta,
        context: TaskContext,
        ref: KeyRef,
        slot: Slot,
        result: CallResult,
        started: Instant,
        finished: Instant,
    ): InferenceResponse =
        when (result) {
            is CallResult.Outcome -> {
                when (val outcome = result.outcome) {
                    is ProviderOutcome.Completed -> {
                        succeed(provider, request, meta, context, ref, outcome, started, finished)
                    }

                    is ProviderOutcome.Unavailable -> {
                        if (!outcome.invoked) {
                            keys.release(ref)
                            quota.refund(slot)
                            reject(meta, request, context, AuditOutcome.PROVIDER_UNAVAILABLE, "PROVIDER_NOT_INVOKED", 503)
                            throw ProblemException(503, "DEPENDENCY_UNAVAILABLE", retryAfterSeconds = 1)
                        }
                        fail(provider, request, meta, context, ref, Failure.UNAVAILABLE, started, finished)
                    }
                }
            }

            CallResult.TimedOutBeforeStart -> {
                keys.release(ref)
                quota.refund(slot)
                reject(meta, request, context, AuditOutcome.TIMED_OUT, "TIMEOUT_BEFORE_PROVIDER_START", 504)
                throw timeout()
            }

            CallResult.TimedOutAfterStart -> {
                fail(provider, request, meta, context, ref, Failure.TIMEOUT, started, finished)
            }
        }

    /** Runs the provider under an atomic start guard so a timeout before start never stores a final 504. */
    @Suppress("ReturnCount")
    private fun call(
        provider: AiProvider,
        request: ProviderRequest,
        remaining: Duration,
    ): CallResult {
        val state = AtomicReference(CallState.QUEUED)
        val future =
            try {
                executor.submit<ProviderOutcome> {
                    if (!state.compareAndSet(CallState.QUEUED, CallState.RUNNING)) {
                        ProviderOutcome.Unavailable(invoked = false)
                    } else {
                        provider.infer(request)
                    }
                }
            } catch (_: RejectedExecutionException) {
                return CallResult.Outcome(ProviderOutcome.Unavailable(invoked = false))
            }
        return try {
            CallResult.Outcome(future.get(remaining.toNanos(), TimeUnit.NANOSECONDS))
        } catch (_: TimeoutException) {
            if (state.compareAndSet(CallState.QUEUED, CallState.CANCELLED_BEFORE_START)) {
                future.cancel(true)
                CallResult.TimedOutBeforeStart
            } else {
                future.cancel(true)
                CallResult.TimedOutAfterStart
            }
        } catch (_: ExecutionException) {
            val invoked = state.get() == CallState.RUNNING
            CallResult.Outcome(ProviderOutcome.Unavailable(invoked = invoked))
        } catch (interrupted: InterruptedException) {
            state.compareAndSet(CallState.QUEUED, CallState.CANCELLED_BEFORE_START)
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }

    @Suppress("LongParameterList")
    private fun succeed(
        provider: AiProvider,
        request: InferenceRequest,
        meta: RequestMeta,
        context: TaskContext,
        ref: KeyRef,
        outcome: ProviderOutcome.Completed,
        started: Instant,
        finished: Instant,
    ): InferenceResponse {
        val inferenceId = ids.next()
        val body =
            mapper.writeValueAsString(
                linkedMapOf(
                    "inferenceId" to inferenceId.toString(),
                    "modelId" to request.modelId,
                    "output" to outcome.output,
                    "usage" to
                        linkedMapOf(
                            "inputTokens" to outcome.usage.inputTokens,
                            "outputTokens" to outcome.usage.outputTokens,
                            "cachedInputTokens" to outcome.usage.cachedInputTokens,
                            "reasoningTokens" to outcome.usage.reasoningTokens,
                        ),
                    "cost" to mapOf("amountMinor" to 0),
                ),
            )
        transactions.executeWithoutResult {
            meter.record(attempt(provider, request, meta, context, inferenceId, "SUCCEEDED", started, finished, outcome))
            audit.record(
                entry(meta, request, context, AuditOutcome.SUCCEEDED, null, 200).copy(
                    inferenceId = inferenceId,
                    durationMs = Duration.between(started, finished).toMillis(),
                    usage = outcome.usage,
                    costAmountMinor = 0,
                ),
            )
            keys.complete(ref, 200, body, inferenceId, finished)
        }
        return InferenceResponse(200, body)
    }

    @Suppress("LongParameterList")
    private fun fail(
        provider: AiProvider,
        request: InferenceRequest,
        meta: RequestMeta,
        context: TaskContext,
        ref: KeyRef,
        failure: Failure,
        started: Instant,
        finished: Instant,
    ): InferenceResponse {
        val problem = Problems.problem(failure.status, failure.code, meta.instance, meta.traceId, title = failure.title)
        val body = mapper.writeValueAsString(problem)
        transactions.executeWithoutResult {
            meter.record(attempt(provider, request, meta, context, null, failure.attempt, started, finished, null))
            audit.record(
                entry(meta, request, context, failure.audit, failure.attempt, failure.status)
                    .copy(durationMs = Duration.between(started, finished).toMillis()),
            )
            keys.complete(ref, failure.status, body, null, finished)
        }
        return InferenceResponse(failure.status, body)
    }

    @Suppress("LongParameterList")
    private fun attempt(
        provider: AiProvider,
        request: InferenceRequest,
        meta: RequestMeta,
        context: TaskContext,
        inferenceId: UUID?,
        outcome: String,
        started: Instant,
        finished: Instant,
        completed: ProviderOutcome.Completed?,
    ) = Attempt(
        inferenceId,
        meta.caller.clientId,
        context.agentId,
        request.taskId,
        request.featureKey,
        provider.name,
        request.modelId,
        outcome,
        started,
        finished,
        completed?.usage,
    )

    @Suppress("LongParameterList")
    private fun reject(
        meta: RequestMeta,
        request: InferenceRequest,
        context: TaskContext?,
        outcome: AuditOutcome,
        reason: String?,
        status: Int,
    ) = audit.record(entry(meta, request, context, outcome, reason, status))

    @Suppress("LongParameterList")
    private fun entry(
        meta: RequestMeta,
        request: InferenceRequest,
        context: TaskContext?,
        outcome: AuditOutcome,
        reason: String?,
        status: Int,
    ) = AuditEntry(
        outcome = outcome,
        httpStatus = status,
        traceId = meta.traceId,
        callerClientId = meta.caller.clientId,
        taskId = request.taskId,
        agentId = context?.agentId,
        featureKey = request.featureKey,
        modelId = request.modelId,
        reasonCode = reason,
    )

    private enum class CallState {
        QUEUED,
        RUNNING,
        CANCELLED_BEFORE_START,
    }

    private sealed interface CallResult {
        data class Outcome(
            val outcome: ProviderOutcome,
        ) : CallResult

        data object TimedOutBeforeStart : CallResult

        data object TimedOutAfterStart : CallResult
    }

    private enum class Failure(
        val status: Int,
        val code: String,
        val title: String?,
        val attempt: String,
        val audit: AuditOutcome,
    ) {
        UNAVAILABLE(503, "DEPENDENCY_UNAVAILABLE", null, "PROVIDER_UNAVAILABLE", AuditOutcome.PROVIDER_UNAVAILABLE),
        TIMEOUT(504, "AI_INFERENCE_TIMEOUT", TIMEOUT_TITLE, "TIMED_OUT", AuditOutcome.TIMED_OUT),
    }

    companion object {
        const val OPERATION = "createAiInference"
        const val TIMEOUT_TITLE = "Inference timed out"
        private const val CLAIM_ATTEMPTS = 3
        private val LEASE_MARGIN = Duration.ofSeconds(30)

        fun timeout() = ProblemException(504, "AI_INFERENCE_TIMEOUT", title = TIMEOUT_TITLE)
    }
}
