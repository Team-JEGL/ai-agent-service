package com.github.teamjegl.ai.agent.gateway

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.ServiceTokenUnavailable
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** One logical inference call. Retries reuse [key] and the same body. */
data class InferenceCall(
    val taskId: UUID,
    val featureKey: String,
    val modelId: String,
    val input: String,
    val key: UUID,
    val deadline: Instant,
)

sealed interface InferenceResult {
    data class Completed(
        val inferenceId: UUID,
        val output: String,
        val body: JsonNode,
    ) : InferenceResult

    /** A definite refusal or failure (including a replayed stored 503/504 once retries are spent). */
    data class Failed(
        val status: Int,
        val code: String?,
    ) : InferenceResult

    /** 409: the Gateway still holds an unconfirmed execution for this key. Never resubmit with a new key. */
    data object InProgress : InferenceResult

    /** No answer within the retry limit, deadline or key retention. The result stays unconfirmed. */
    data class Unconfirmed(
        val lastStatus: Int?,
    ) : InferenceResult
}

/** Waits between retries. Replaced by tests. */
fun interface Sleeper {
    fun sleep(duration: Duration)
}

/**
 * Thin client for `createAiInference`. Retry rule (ai-gateway README): only for 503, 504 or a lost
 * response; at most 2 retries (3 sends); honour Retry-After; retry only while both the execution
 * deadline and the D-C09 key retention remain after the wait.
 */
@Component
class GatewayInferenceClient(
    private val properties: AgentProperties,
    private val tokens: ServiceTokenProvider,
    private val clock: Clock,
    private val mapper: JsonMapper,
    private val sleeper: Sleeper = Sleeper { Thread.sleep(it) },
) {
    private val http = HttpClient.newBuilder().connectTimeout(properties.gateway.timeout).build()

    fun infer(call: InferenceCall): InferenceResult {
        val settings = properties.gateway
        val retentionEnd = clock.instant() + settings.keyRetention
        val body =
            mapper.writeValueAsString(
                linkedMapOf(
                    "taskId" to call.taskId.toString(),
                    "featureKey" to call.featureKey,
                    "modelId" to call.modelId,
                    "input" to call.input,
                ),
            )
        var lastStatus: Int? = null
        var attempt = 0
        var sendAgain = clock.instant().isBefore(call.deadline)
        while (sendAgain) {
            val remaining = Duration.between(clock.instant(), call.deadline)
            val response =
                try {
                    send(body, call.key, minOf(remaining, settings.timeout))
                } catch (_: ServiceTokenUnavailable) {
                    return InferenceResult.Failed(0, "SERVICE_TOKEN_UNAVAILABLE")
                }
            lastStatus = response?.statusCode()
            if (response != null && lastStatus !in retryStatuses) return result(response)
            val wait = response?.retryAfter() ?: Duration.ZERO
            sendAgain = attempt < settings.maxRetries && withinLimits(clock.instant() + wait, call.deadline, retentionEnd)
            if (sendAgain && !wait.isZero) sleeper.sleep(wait)
            attempt++
        }
        return InferenceResult.Unconfirmed(lastStatus)
    }

    private fun send(
        body: String,
        key: UUID,
        timeout: Duration,
    ): HttpResponse<String>? {
        val audience = properties.gateway.audience
        val token = tokens.token(audience)
        val request =
            HttpRequest
                .newBuilder(URI.create(properties.gateway.baseUrl + "/api/v1/internal/ai/inferences"))
                .timeout(timeout)
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key.toString())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        return try {
            http.send(request, HttpResponse.BodyHandlers.ofString()).also {
                // A rejected token is dropped so the next call obtains a fresh one; this call still fails.
                if (it.statusCode() == UNAUTHORIZED) tokens.invalidate(audience, token)
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun result(response: HttpResponse<String>): InferenceResult {
        val json = runCatching { mapper.readTree(response.body()) }.getOrNull()
        val status = response.statusCode()
        return when {
            status == 200 && json != null -> {
                InferenceResult.Completed(
                    UUID.fromString(json.path("inferenceId").asString()),
                    json.path("output").asString(),
                    json,
                )
            }

            status == 409 && json?.path("code")?.asString() == "IDEMPOTENCY_REQUEST_IN_PROGRESS" -> {
                InferenceResult.InProgress
            }

            else -> {
                InferenceResult.Failed(status, json?.path("code")?.asString())
            }
        }
    }

    /** Retry only if both the execution deadline and the key retention remain after the wait. */
    private fun withinLimits(
        resumeAt: Instant,
        deadline: Instant,
        retentionEnd: Instant,
    ) = resumeAt.isBefore(deadline) && resumeAt.isBefore(retentionEnd)

    private fun HttpResponse<String>.retryAfter(): Duration? =
        headers()
            .firstValue("Retry-After")
            .map { it.toLongOrNull() }
            .orElse(null)
            ?.let(Duration::ofSeconds)

    private companion object {
        val retryStatuses = setOf(503, 504)
        const val UNAUTHORIZED = 401
    }
}
