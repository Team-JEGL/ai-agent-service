package com.github.teamjegl.ai.agent.provisioning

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
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.util.UUID

/** The outcome of one remote provisioning step. Codes are fixed identifiers, never remote text. */
sealed interface StepResult {
    data class Done(
        val accountId: UUID,
    ) : StepResult

    /**
     * Worth retrying with the same key: no token, network or timeout, 401/403/404/429/5xx or an unreadable answer.
     * [streak] says how the answer affects the count of consecutive 403s.
     */
    data class Retry(
        val code: String,
        val streak: ForbiddenStreak = ForbiddenStreak.RESET,
    ) : StepResult

    /** A definite refusal (400/409/412/422): the same request will not succeed. */
    data class Rejected(
        val code: String,
    ) : StepResult
}

/** How one retryable outcome changes a key's consecutive-403 count. */
enum class ForbiddenStreak {
    /** The service answered something other than 403. */
    RESET,

    /** No answer from the service (no token, network, timeout): the count stays as it is. */
    KEEP,

    /** The service answered 403. */
    INCREMENT,
}

/**
 * auth-service `POST /api/v1/internal/ai-accounts` and user-service `PUT /api/v1/internal/ai-profiles/{userId}`
 * with `svc-ai-agent` service tokens (audiences `auth-service` and `user-service`). Redirects are not followed,
 * each exchange including its body must finish within the provisioning timeout, bodies are capped at 64 KiB and
 * error bodies are read only for their `code`.
 *
 * 404 is retried rather than taken as a refusal: a misrouted proxy or a missing deployment answers 404 too, and
 * failing the key at the profile step would leave an auth-service account without a profile.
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

    /**
     * Creates or returns the AI account for [key] (idempotent in auth-service). [renewTokenOnForbidden]: whether a
     * 403 also drops the service token (see `AiUserProvisioner`); a 401 always does.
     */
    fun provisionAccount(
        key: String,
        renewTokenOnForbidden: Boolean = true,
    ): StepResult {
        val body = mapper.writeValueAsString(mapOf("provisioningKey" to key))
        val request = post(URI.create(settings.authBaseUrl + "/api/v1/internal/ai-accounts"), body)
        return call(AUTH_AUDIENCE, "AUTH", request, renewTokenOnForbidden) { json ->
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
        renewTokenOnForbidden: Boolean = true,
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
        return call(USER_AUDIENCE, "USER", request, renewTokenOnForbidden) { json ->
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
        renewTokenOnForbidden: Boolean,
        success: (JsonNode) -> StepResult,
    ): StepResult {
        val token =
            try {
                tokens.token(audience)
            } catch (_: ServiceTokenUnavailable) {
                return StepResult.Retry("SERVICE_TOKEN_UNAVAILABLE", ForbiddenStreak.KEEP)
            }
        return when (val sent = send(builder.header("Authorization", "Bearer $token").build())) {
            is Sent.Answer -> answer(Caller(audience, prefix, token, renewTokenOnForbidden), sent.response, success)
            Sent.Timeout -> StepResult.Retry("${prefix}_TIMEOUT", ForbiddenStreak.KEEP)
            Sent.Unreachable -> StepResult.Retry("${prefix}_UNREACHABLE", ForbiddenStreak.KEEP)
        }
    }

    /** Who sent a call: the audience and token used, the code prefix, and whether a 403 drops the token. */
    private class Caller(
        val audience: String,
        val prefix: String,
        val token: String,
        val renewTokenOnForbidden: Boolean,
    ) {
        override fun toString() = "Caller(audience=$audience)"
    }

    private fun answer(
        caller: Caller,
        response: BoundedResponse,
        success: (JsonNode) -> StepResult,
    ): StepResult {
        val status = response.status
        val prefix = caller.prefix
        // 401: the token was refused, so the next call gets a new one. 403: the token may predate a scope fix, but a
        // single 403 may also be transient, so the caller decides. The provider replaces a token no sooner than its
        // reissue interval after issuing it either way.
        if (status == UNAUTHORIZED || (status == FORBIDDEN && caller.renewTokenOnForbidden)) {
            tokens.invalidate(caller.audience, caller.token)
        }
        val json = if (response.tooLarge) null else read(response.body)
        return when (status) {
            in SUCCESS -> json?.let(success) ?: StepResult.Retry("${prefix}_RESPONSE_INVALID")
            in REJECTED -> StepResult.Rejected(json?.text("code")?.takeIf(CODE::matches) ?: "${prefix}_REJECTED_$status")
            FORBIDDEN -> StepResult.Retry("${prefix}_STATUS_$status", ForbiddenStreak.INCREMENT)
            else -> StepResult.Retry("${prefix}_STATUS_$status")
        }
    }

    private sealed interface Sent {
        class Answer(
            val response: BoundedResponse,
        ) : Sent

        data object Timeout : Sent

        data object Unreachable : Sent
    }

    private fun send(request: HttpRequest): Sent =
        try {
            Sent.Answer(BoundedHttp.send(http, request, settings.timeout, MAXIMUM_BODY))
        } catch (_: HttpTimeoutException) {
            Sent.Timeout
        } catch (_: IOException) {
            Sent.Unreachable
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Sent.Unreachable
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

    private companion object {
        const val AUTH_AUDIENCE = "auth-service"
        const val USER_AUDIENCE = "user-service"
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val MAXIMUM_BODY = 64 * 1024
        val SUCCESS = setOf(200, 201)
        val REJECTED = setOf(400, 409, 412, 422)
        val CODE = Regex("^[A-Z][A-Z0-9_]{0,63}$")
    }
}
