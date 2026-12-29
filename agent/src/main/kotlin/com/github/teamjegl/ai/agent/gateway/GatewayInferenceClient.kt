package com.github.teamjegl.ai.agent.gateway

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.shared.BoundedHttp
import com.github.teamjegl.ai.shared.BoundedResponse
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.ServiceTokenUnavailable
import com.github.teamjegl.ai.shared.parseUuid7
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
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
    val systemInstruction: String? = null,
    val userContext: String? = null,
)

sealed interface InferenceResult {
    data class Completed(
        val inferenceId: UUID,
        val output: String,
        val body: JsonNode,
    ) : InferenceResult

    /**
     * A definite refusal or failure. [code] is the Gateway's problem code, or `GATEWAY_RESPONSE_INVALID` /
     * `GATEWAY_RESPONSE_TOO_LARGE` for an answer this client could not accept.
     */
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
 *
 * Each send — connect, headers and body — must finish within `gateway.timeout` (or what is left of the deadline),
 * enforced by [BoundedHttp]; a send that runs out counts as a lost response. Bodies are read up to
 * `gateway.max-response-bytes`; a larger one is never parsed. Redirects are not followed.
 */
@Component
class GatewayInferenceClient(
    private val properties: AgentProperties,
    private val tokens: ServiceTokenProvider,
    private val clock: Clock,
    private val mapper: JsonMapper,
    private val sleeper: Sleeper = Sleeper { Thread.sleep(it) },
) {
    private val http =
        HttpClient
            .newBuilder()
            .connectTimeout(properties.gateway.timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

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
                ).apply {
                    call.systemInstruction?.let { put("systemInstruction", it) }
                    call.userContext?.let { put("userContext", it) }
                },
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
            lastStatus = response?.status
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
    ): BoundedResponse? {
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
            BoundedHttp.send(http, request, timeout, properties.gateway.maxResponseBytes).also {
                // A rejected token is dropped so the next call obtains a fresh one; this call still fails.
                if (it.status == UNAUTHORIZED) tokens.invalidate(audience, token)
            }
        } catch (_: IOException) {
            // Includes running out of time (HttpTimeoutException): the response is lost, the key may be retried.
            null
        }
    }

    private fun result(response: BoundedResponse): InferenceResult {
        val status = response.status
        if (response.tooLarge) return InferenceResult.Failed(status, "GATEWAY_RESPONSE_TOO_LARGE")
        val json = read(response.body)
        val code = json?.text("code")?.takeIf(CODE::matches)
        return when {
            status == 200 -> completed(json) ?: InferenceResult.Failed(status, "GATEWAY_RESPONSE_INVALID")
            status == 409 && code == "IDEMPOTENCY_REQUEST_IN_PROGRESS" -> InferenceResult.InProgress
            else -> InferenceResult.Failed(status, code)
        }
    }

    /** A 200 answer must carry a UUIDv7 `inferenceId` and a text `output`; anything else is not a result. */
    private fun completed(json: JsonNode?): InferenceResult.Completed? {
        val id = parseUuid7(json?.text("inferenceId")) ?: return null
        val output = json?.text("output") ?: return null
        return InferenceResult.Completed(id, output, json)
    }

    // Parse failures carry no cause or message: they could quote the remote body.
    @Suppress("SwallowedException")
    private fun read(body: ByteArray): JsonNode? =
        try {
            mapper.readTree(body)?.takeIf { it.isObject }
        } catch (_: JacksonException) {
            null
        }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.asString()

    /** Retry only if both the execution deadline and the key retention remain after the wait. */
    private fun withinLimits(
        resumeAt: Instant,
        deadline: Instant,
        retentionEnd: Instant,
    ) = resumeAt.isBefore(deadline) && resumeAt.isBefore(retentionEnd)

    private fun BoundedResponse.retryAfter(): Duration? =
        headers
            .firstValue("Retry-After")
            .map { it.toLongOrNull() }
            .orElse(null)
            ?.let(Duration::ofSeconds)

    private companion object {
        val retryStatuses = setOf(503, 504)
        const val UNAUTHORIZED = 401
        val CODE = Regex("^[A-Z][A-Z0-9_]{0,63}$")
    }
}
