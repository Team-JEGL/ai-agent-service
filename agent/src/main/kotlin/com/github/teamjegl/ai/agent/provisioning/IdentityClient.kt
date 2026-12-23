package com.github.teamjegl.ai.agent.provisioning

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.ServiceTokenUnavailable
import com.github.teamjegl.ai.shared.parseUuid7
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.UUID

/** The outcome of one remote provisioning step. Codes are fixed identifiers, never remote text. */
sealed interface StepResult {
    data class Done(
        val accountId: UUID,
    ) : StepResult

    /** Worth retrying with the same key: token, network, 401/403/429/5xx or an unreadable answer. */
    data class Retry(
        val code: String,
    ) : StepResult

    /** A definite refusal (400/404/409/412/422): the same request will not succeed. */
    data class Rejected(
        val code: String,
    ) : StepResult
}

/**
 * auth-service `POST /api/v1/internal/ai-accounts` and user-service `PUT /api/v1/internal/ai-profiles/{userId}`
 * with `svc-ai-agent` service tokens (audiences `auth-service` and `user-service`). Redirects are not followed and
 * error bodies are read only for their `code`.
 */
@Component
class IdentityClient(
    private val properties: AgentProperties,
    private val tokens: ServiceTokenProvider,
    private val mapper: JsonMapper,
) {
    private val settings = properties.provisioning
    private val http =
        HttpClient
            .newBuilder()
            .connectTimeout(settings.timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    /** Creates or returns the AI account for [key] (idempotent in auth-service). */
    fun provisionAccount(key: String): StepResult {
        val body = mapper.writeValueAsString(mapOf("provisioningKey" to key))
        return call(AUTH_AUDIENCE, "AUTH", post(URI.create(settings.authBaseUrl + "/api/v1/internal/ai-accounts"), body)) { json ->
            val id = parseUuid7(json.text("accountId"))
            val valid =
                json.text("accountType") == "AI_AGENT" && json.text("provisioningKey") == key && json.text("status") == "ACTIVE"
            if (id != null && valid) StepResult.Done(id) else StepResult.Retry("AUTH_RESPONSE_INVALID")
        }
    }

    /** Creates or confirms the AI profile for [accountId] at [profile]'s approved config version. */
    fun upsertProfile(
        accountId: UUID,
        profile: AiProfileSpec,
    ): StepResult {
        val body =
            mapper.writeValueAsString(
                linkedMapOf(
                    "approvedConfigVersion" to profile.approvedConfigVersion,
                    "nickname" to profile.nickname,
                    "bio" to profile.bio,
                ),
            )
        val path = "/api/v1/internal/ai-profiles/" + URLEncoder.encode(accountId.toString(), StandardCharsets.UTF_8)
        val request = base(URI.create(settings.userBaseUrl + path)).PUT(HttpRequest.BodyPublishers.ofString(body))
        return call(USER_AUDIENCE, "USER", request) { json ->
            val ready =
                json.text("userId") == accountId.toString() &&
                    json.text("actorKind") == "AI" &&
                    json.path("ready").asBoolean(false) &&
                    json.path("approvedConfigVersion").asLong(0) == profile.approvedConfigVersion
            if (ready) StepResult.Done(accountId) else StepResult.Retry("USER_RESPONSE_INVALID")
        }
    }

    private fun post(
        uri: URI,
        body: String,
    ) = base(uri).POST(HttpRequest.BodyPublishers.ofString(body))

    private fun base(uri: URI): HttpRequest.Builder =
        HttpRequest
            .newBuilder(uri)
            .timeout(settings.timeout)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")

    private fun call(
        audience: String,
        prefix: String,
        builder: HttpRequest.Builder,
        success: (JsonNode) -> StepResult,
    ): StepResult {
        val token =
            try {
                tokens.token(audience)
            } catch (_: ServiceTokenUnavailable) {
                return StepResult.Retry("SERVICE_TOKEN_UNAVAILABLE")
            }
        val response = send(builder.header("Authorization", "Bearer $token").build()) ?: return StepResult.Retry("${prefix}_UNREACHABLE")
        val status = response.statusCode()
        if (status == UNAUTHORIZED) tokens.invalidate(audience, token)
        val json = read(response.body())
        return when (status) {
            in SUCCESS -> json?.let(success) ?: StepResult.Retry("${prefix}_RESPONSE_INVALID")
            in REJECTED -> StepResult.Rejected(json?.text("code")?.takeIf(CODE::matches) ?: "${prefix}_REJECTED_$status")
            else -> StepResult.Retry("${prefix}_STATUS_$status")
        }
    }

    private fun send(request: HttpRequest): HttpResponse<String>? =
        try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (_: IOException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }

    // Parse failures carry no cause or message: they could quote the remote body.
    @Suppress("SwallowedException")
    private fun read(body: String?): JsonNode? =
        try {
            body?.takeIf { it.length <= MAXIMUM_BODY }?.let(mapper::readTree)?.takeIf { it.isObject }
        } catch (_: JacksonException) {
            null
        }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.asString()

    private companion object {
        const val AUTH_AUDIENCE = "auth-service"
        const val USER_AUDIENCE = "user-service"
        const val UNAUTHORIZED = 401
        const val MAXIMUM_BODY = 64 * 1024
        val SUCCESS = setOf(200, 201)
        val REJECTED = setOf(400, 404, 409, 412, 422)
        val CODE = Regex("^[A-Z][A-Z0-9_]{0,63}$")
    }
}
