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
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
@Suppress("TooManyFunctions")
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
        val deadline = listOfNotNull(started + properties.inference.timeout, context.deadline).min()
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
            return execute(request, meta, context, ref, deadline, started)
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
        deadline: Instant,
        started: Instant,
    ): InferenceResponse {
        val provider = providers.firstOrNull { it.supports(request.modelId) }
        val remaining = Duration.between(clock.instant(), deadline)
        if (provider == null || remaining <= Duration.ZERO) {
            // Known not to have reached the provider: nothing is stored and the same key may run again.
            keys.release(ref)
            if (provider == null) {
                throw ProblemException(400, Problems.VALIDATION_FAILED, listOf(FieldError("/modelId", "UNSUPPORTED_VALUE")))
            }
            reject(meta, request, context, AuditOutcome.TIMED_OUT, "DEADLINE_BEFORE_PROVIDER", 504)
            throw timeout()
        }
        val outcome =
            call(provider, ProviderRequest(request.modelId, request.input, properties.inference.maxOutputTokens, deadline), remaining)
        val finished = clock.instant()
        return when (outcome) {
            is ProviderOutcome.Completed -> {
                succeed(provider, request, meta, context, ref, outcome, started, finished)
            }

            is ProviderOutcome.Unavailable -> {
                if (!outcome.invoked) {
                    keys.release(ref)
                    reject(meta, request, context, AuditOutcome.PROVIDER_UNAVAILABLE, "PROVIDER_NOT_INVOKED", 503)
                    throw ProblemException(503, "DEPENDENCY_UNAVAILABLE", retryAfterSeconds = 1)
                }
                fail(provider, request, meta, context, ref, Failure.UNAVAILABLE, started, finished)
            }

            null -> {
                fail(provider, request, meta, context, ref, Failure.TIMEOUT, started, finished)
            }
        }
    }

    /** Runs the provider; null means the deadline passed and the call was cancelled. */
    private fun call(
        provider: AiProvider,
        request: ProviderRequest,
        remaining: Duration,
    ): ProviderOutcome? {
        val future = executor.submit<ProviderOutcome> { provider.infer(request) }
        return try {
            future.get(remaining.toNanos(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: ExecutionException) {
            ProviderOutcome.Unavailable(invoked = true)
        } catch (interrupted: InterruptedException) {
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
        keys.complete(ref, 200, body, inferenceId, finished)
        meter.record(attempt(provider, request, meta, context, inferenceId, "SUCCEEDED", started, finished, outcome))
        audit.record(
            entry(meta, request, context, AuditOutcome.SUCCEEDED, null, 200).copy(
                inferenceId = inferenceId,
                durationMs = Duration.between(started, finished).toMillis(),
                usage = outcome.usage,
                costAmountMinor = 0,
            ),
        )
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
        keys.complete(ref, failure.status, body, null, finished)
        meter.record(attempt(provider, request, meta, context, null, failure.attempt, started, finished, null))
        audit.record(
            entry(meta, request, context, failure.audit, failure.attempt, failure.status)
                .copy(durationMs = Duration.between(started, finished).toMillis()),
        )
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
