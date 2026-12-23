package com.github.teamjegl.ai.shared

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Outbound SAS client settings (D-V41-27, AUTH_INTERFACE §7). [jwk] is the path of a mounted private RSA JWK
 * (`private_key_jwt`); only its public half belongs at the client's registered `jwks-uri`. Blank [jwk] keeps
 * the service on [ServiceTokenProvider.UNCONFIGURED], so every outbound call fails closed.
 * [scopes] maps each target audience to the single service scope requested for it. [timeout] bounds a whole token
 * request including its response body. [reissueInterval] is the least time between issuing a token and replacing it
 * because a resource server rejected it (401), so a persistent 401 cannot drive the token endpoint at request rate.
 */
data class ServiceClientProperties(
    val clientId: String = "",
    val jwk: String = "",
    val tokenUri: String = "",
    val scopes: Map<String, String> = emptyMap(),
    val refreshSkew: Duration = Duration.ofSeconds(60),
    val timeout: Duration = Duration.ofSeconds(5),
    val failureBackoff: Duration = Duration.ofSeconds(5),
    val reissueInterval: Duration = Duration.ofSeconds(30),
) {
    val configured: Boolean get() = jwk.isNotBlank()

    override fun toString() = "ServiceClientProperties(clientId=$clientId, configured=$configured, scopes=$scopes)"
}

/** Raised for token endpoint failures. Messages carry only the client, audience and status, never tokens. */
internal class TokenIssueFailure(
    message: String,
) : RuntimeException(message, null, false, false)

/**
 * SAS client_credentials token provider authenticating with a `private_key_jwt` client assertion (RFC 7523).
 *
 * - One cached token per audience, replaced [ServiceClientProperties.refreshSkew] before it expires
 *   (at most half its lifetime) or after [invalidate].
 * - Single flight: concurrent callers for one audience wait for one token request; audiences do not block
 *   each other.
 * - Fail closed: any endpoint, response or signing problem — including a body that breaks off or stalls past
 *   [ServiceClientProperties.timeout] — raises [ServiceTokenUnavailable]. A still-valid cached token keeps serving
 *   while a refresh fails; after a failure the endpoint is not asked again for [ServiceClientProperties.failureBackoff].
 * - A token dropped by [invalidate] is replaced no sooner than [ServiceClientProperties.reissueInterval] after it
 *   was issued; until then calls fail closed. A persistent 401 thus costs at most one token request per interval.
 * - Tokens, assertions and response bodies never reach logs, exception messages or `toString`.
 */
class ClientCredentialsTokenProvider(
    private val clientId: String,
    private val key: RSAKey,
    private val tokenUri: URI,
    private val assertionAudience: String,
    scopes: Map<String, String>,
    private val clock: Clock,
    private val refreshSkew: Duration = Duration.ofSeconds(60),
    private val timeout: Duration = Duration.ofSeconds(5),
    private val failureBackoff: Duration = Duration.ofSeconds(5),
    private val reissueInterval: Duration = Duration.ofSeconds(30),
) : ServiceTokenProvider {
    private val http: HttpClient = defaultClient(timeout)
    private val slots = scopes.mapValues { (_, scope) -> Slot(scope) }

    init {
        require(clientId.isNotBlank()) { "client id is required" }
        require(!refreshSkew.isNegative && !failureBackoff.isNegative && !reissueInterval.isNegative && timeout > Duration.ZERO)
        require(tokenUri.isAbsolute && tokenUri.userInfo == null && tokenUri.query == null) { "invalid token URI" }
        require(slots.isNotEmpty() && slots.values.all { SCOPE.matches(it.scope) }) { "one valid scope per audience is required" }
        require(key.isPrivate && key.size() >= MINIMUM_KEY_BITS && !key.keyID.isNullOrBlank()) {
            "a private RSA key of at least $MINIMUM_KEY_BITS bits with a kid is required"
        }
    }

    override fun token(audience: String): String {
        val slot = slots[audience] ?: throw ServiceTokenUnavailable()
        slot.cached?.takeIf { clock.instant().isBefore(it.refreshAt) }?.let { return it.value }
        return slot.lock.withLock { refresh(audience, slot) }
    }

    override fun invalidate(
        audience: String,
        token: String,
    ) {
        val slot = slots[audience] ?: return
        slot.lock.withLock {
            val cached = slot.cached?.takeIf { it.value == token } ?: return
            slot.cached = null
            val earliest = cached.issuedAt.plus(reissueInterval)
            slot.retryAt = slot.retryAt?.let { maxOf(it, earliest) } ?: earliest
            logger.warn(
                "Service token rejected by a resource server: client={} audience={} reissueNotBefore={}",
                clientId,
                audience,
                earliest,
            )
        }
    }

    private fun refresh(
        audience: String,
        slot: Slot,
    ): String {
        val now = clock.instant()
        val cached = slot.cached
        // Another caller may have refreshed while this one waited for the lock.
        if (cached != null && now.isBefore(cached.refreshAt)) return cached.value
        val stillValid = cached?.takeIf { now.plus(MINIMUM_REMAINING).isBefore(it.expiresAt) }
        if (slot.retryAt?.let(now::isBefore) == true) return stillValid?.value ?: throw ServiceTokenUnavailable()
        return try {
            issue(slot.scope, now)
                .also {
                    slot.cached = it
                    slot.retryAt = null
                }.value
        } catch (failure: TokenIssueFailure) {
            slot.retryAt = now.plus(failureBackoff)
            if (stillValid == null) slot.cached = null
            // Only fixed reason codes and identifiers are logged; never tokens, assertions or response bodies.
            logger.warn(
                "Service token request failed: client={} audience={} reason={} servingCached={}",
                clientId,
                audience,
                failure.message,
                stillValid != null,
            )
            stillValid?.value ?: throw ServiceTokenUnavailable()
        }
    }

    private fun issue(
        scope: String,
        now: Instant,
    ): Cached {
        val form =
            formBody(
                linkedMapOf(
                    "grant_type" to "client_credentials",
                    "scope" to scope,
                    "client_id" to clientId,
                    "client_assertion_type" to ASSERTION_TYPE,
                    "client_assertion" to assertion(now),
                ),
            )
        val request =
            HttpRequest
                .newBuilder(tokenUri)
                .timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build()
        val response = send(request)
        if (response.status !in SUCCESS) throw TokenIssueFailure("TOKEN_ENDPOINT_STATUS_${response.status}")
        if (response.tooLarge) throw TokenIssueFailure("TOKEN_RESPONSE_TOO_LARGE")
        return parse(read(response.body), scope, now) ?: throw TokenIssueFailure("TOKEN_RESPONSE_UNUSABLE")
    }

    /**
     * Sends the token request and reads at most one byte past the response cap of a 2xx answer, all within
     * [timeout]. Error bodies are never read. A connection or body that fails or stalls becomes a [TokenIssueFailure].
     */
    private fun send(request: HttpRequest): BoundedResponse =
        try {
            BoundedHttp.send(http, request, timeout, MAXIMUM_RESPONSE_BYTES) { it in SUCCESS }
        } catch (_: HttpTimeoutException) {
            throw TokenIssueFailure("TOKEN_ENDPOINT_TIMEOUT")
        } catch (_: IOException) {
            throw TokenIssueFailure("TOKEN_ENDPOINT_UNREACHABLE")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw TokenIssueFailure("TOKEN_REQUEST_INTERRUPTED")
        }

    // Parse failures carry no cause: parser messages can quote the response, which holds the token.
    @Suppress("SwallowedException")
    private fun read(body: ByteArray): Map<String, Any?>? =
        try {
            MAPPER.readValue(body, RESPONSE_TYPE)
        } catch (_: JacksonException) {
            null
        }

    private fun parse(
        response: Map<String, Any?>?,
        scope: String,
        now: Instant,
    ): Cached? {
        if (response == null) return null
        // The value goes into an Authorization header; anything outside RFC 6750 b64token is refused.
        val value = (response["access_token"] as? String)?.takeIf { it.length <= MAXIMUM_TOKEN_LENGTH && B64TOKEN.matches(it) }
        val seconds = (response["expires_in"] as? Number)?.toLong()?.takeIf { it in 1..MAXIMUM_LIFETIME_SECONDS }
        val bearer = (response["token_type"] as? String).equals("Bearer", ignoreCase = true)
        val scoped = (response["scope"] as? String)?.split(' ')?.contains(scope) ?: true
        val usable = bearer && scoped
        if (value == null || seconds == null || !usable) return null
        val validity = Duration.ofSeconds(seconds)
        val expiresAt = now.plus(validity)
        return Cached(value, now, expiresAt.minus(minOf(refreshSkew, validity.dividedBy(2))), expiresAt)
    }

    private fun assertion(now: Instant): String {
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(clientId)
                .subject(clientId)
                .audience(assertionAudience)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(ASSERTION_LIFETIME)))
                .jwtID(UUID.randomUUID().toString())
                .build()
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build()
        return try {
            SignedJWT(header, claims).apply { sign(RSASSASigner(key)) }.serialize()
        } catch (_: JOSEException) {
            // The signer's message may describe the key; only a fixed code leaves this method.
            throw TokenIssueFailure("CLIENT_ASSERTION_FAILED")
        }
    }

    private class Slot(
        val scope: String,
    ) {
        val lock = ReentrantLock()

        @Volatile var cached: Cached? = null

        var retryAt: Instant? = null
    }

    private class Cached(
        val value: String,
        val issuedAt: Instant,
        val refreshAt: Instant,
        val expiresAt: Instant,
    ) {
        override fun toString() = "Cached(refreshAt=$refreshAt, expiresAt=$expiresAt)"
    }

    override fun toString() = "ClientCredentialsTokenProvider(clientId=$clientId, tokenUri=$tokenUri, audiences=${slots.keys})"

    companion object {
        private val logger = LoggerFactory.getLogger(ClientCredentialsTokenProvider::class.java)
        private const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
        private val ASSERTION_LIFETIME: Duration = Duration.ofMinutes(1)
        private val MINIMUM_REMAINING: Duration = Duration.ofSeconds(5)
        private val SUCCESS = 200..299
        private const val MINIMUM_KEY_BITS = 2048
        private const val MAXIMUM_RESPONSE_BYTES = 64 * 1024
        private const val MAXIMUM_TOKEN_LENGTH = 4096
        private const val MAXIMUM_LIFETIME_SECONDS = 86_400L
        private val B64TOKEN = Regex("[A-Za-z0-9._~+/-]+=*")
        private val SCOPE = Regex("[!#-\\[\\]-~]+")
        private val MAPPER: JsonMapper = JsonMapper.shared()
        private val RESPONSE_TYPE = object : TypeReference<Map<String, Any?>>() {}

        /** Redirects are never followed, so a token request cannot be forwarded to another host. */
        private fun defaultClient(timeout: Duration): HttpClient =
            HttpClient
                .newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()

        private fun formBody(fields: Map<String, String>): String =
            fields.entries.joinToString("&") { (name, value) ->
                URLEncoder.encode(name, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8)
            }

        /**
         * Builds the provider from [properties]. Without a client key the service stays fail-closed
         * ([ServiceTokenProvider.UNCONFIGURED]). The token endpoint defaults to `<issuer>/oauth2/token`, which is
         * also always the client assertion audience.
         */
        fun from(
            properties: ServiceClientProperties,
            issuer: String,
            clock: Clock,
        ): ServiceTokenProvider {
            if (!properties.configured) {
                logger.warn("No SAS client key configured; outbound service calls fail closed")
                return ServiceTokenProvider.UNCONFIGURED
            }
            val endpoint = issuer.trimEnd('/') + "/oauth2/token"
            return ClientCredentialsTokenProvider(
                clientId = properties.clientId,
                key = signingKey(Path.of(properties.jwk)),
                tokenUri = URI.create(properties.tokenUri.ifBlank { endpoint }),
                assertionAudience = endpoint,
                scopes = properties.scopes,
                clock = clock,
                refreshSkew = properties.refreshSkew,
                timeout = properties.timeout,
                failureBackoff = properties.failureBackoff,
                reissueInterval = properties.reissueInterval,
            )
        }

        /** Reads the mounted private JWK. Errors name the requirement, never the key material. */
        fun signingKey(path: Path): RSAKey {
            val key =
                try {
                    RSAKey.parse(Files.readString(path))
                } catch (_: java.text.ParseException) {
                    throw IllegalArgumentException("service client JWK is not an RSA JWK")
                }
            require(key.algorithm == null || key.algorithm == JWSAlgorithm.RS256) { "service client JWK must be RS256" }
            require(key.keyUse == null || key.keyUse == KeyUse.SIGNATURE) { "service client JWK must be a signing key" }
            return key
        }
    }
}
