package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.shared.PlatformTokens
import com.github.teamjegl.ai.shared.TestIssuer
import com.github.teamjegl.ai.shared.TokenKind
import com.github.teamjegl.ai.shared.TokenSettings
import com.github.teamjegl.common.core.UuidV7Generator
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.springframework.security.oauth2.jwt.JwtException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-process stand-ins for the auth-service and user-service internal AI APIs, following their merged contracts
 * (`AiAccountHttp`, `ai-internal-profiles.openapi.yaml`). Bearer tokens are verified like the real resource
 * servers do: signature through the [TestIssuer] JWKS, audience, service token kind, client and scope.
 */
class IdentityStubs : AutoCloseable {
    private val mapper = JsonMapper.shared()
    private val ids = UuidV7Generator()
    private val authDecoder = PlatformTokens.decoder(TokenSettings(TestIssuer.issuer, TestIssuer.jwks, "auth-service"))
    private val userDecoder = PlatformTokens.decoder(TokenSettings(TestIssuer.issuer, TestIssuer.jwks, "user-service"))

    /** provisioningKey → accountId. */
    val accounts = ConcurrentHashMap<String, UUID>()

    /** userId → (approvedConfigVersion, nickname, bio). */
    val profiles = ConcurrentHashMap<UUID, Triple<Long, String, String?>>()
    val humanUsers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    val authCalls = AtomicInteger()
    val userCalls = AtomicInteger()

    /** Authorized calls per provisioningKey (auth) and per userId (user). */
    val authCallsByKey = ConcurrentHashMap<String, AtomicInteger>()
    val userCallsById = ConcurrentHashMap<UUID, AtomicInteger>()

    /** Runs at the start of every call, e.g. to let test time pass while a call is in flight. */
    @Volatile var onCall: (() -> Unit)? = null
    val unauthorized = AtomicInteger()

    /** Statuses returned (in order) before the auth stub processes a request. */
    val authFailures = ConcurrentLinkedQueue<Int>()

    /** Statuses returned (in order) after the auth stub stored the account: a lost success response. */
    val authLostResponses = ConcurrentLinkedQueue<Int>()
    val userFailures = ConcurrentLinkedQueue<Int>()

    /** Raw bodies sent (in order) with 200 in place of a successful answer, e.g. to break response validation. */
    val authBodies = ConcurrentLinkedQueue<String>()
    val userBodies = ConcurrentLinkedQueue<String>()

    @Volatile var delayMillis = 0L

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newVirtualThreadPerTaskExecutor()
            createContext("/api/v1/internal/ai-accounts") { exchange -> exchange.use(::account) }
            createContext("/api/v1/internal/ai-profiles/") { exchange -> exchange.use(::profile) }
            start()
        }

    val baseUrl = "http://127.0.0.1:${server.address.port}"

    fun reset() {
        accounts.clear()
        profiles.clear()
        humanUsers.clear()
        authCalls.set(0)
        userCalls.set(0)
        authCallsByKey.clear()
        userCallsById.clear()
        onCall = null
        unauthorized.set(0)
        authFailures.clear()
        authLostResponses.clear()
        userFailures.clear()
        authBodies.clear()
        userBodies.clear()
        delayMillis = 0
    }

    override fun close() = server.stop(0)

    private fun account(exchange: HttpExchange) {
        authCalls.incrementAndGet()
        onCall?.invoke()
        if (delayMillis > 0) Thread.sleep(delayMillis)
        if (!authorized(exchange, authDecoder, "auth.ai-account:provision")) return
        val key = mapper.readTree(exchange.requestBody.readAllBytes()).path("provisioningKey").asString()
        authCallsByKey.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
        authFailures.poll()?.let { return respond(exchange, it, problem("INTERNAL_ERROR")) }
        var created = false
        val id =
            accounts.computeIfAbsent(key) {
                created = true
                ids.next()
            }
        val replaced = authLostResponses.poll()?.let { it to problem("INTERNAL_ERROR") } ?: authBodies.poll()?.let { 200 to it }
        if (replaced != null) return respond(exchange, replaced.first, replaced.second)
        val body =
            mapOf(
                "accountId" to id.toString(),
                "accountType" to "AI_AGENT",
                "provisioningKey" to key,
                "status" to "ACTIVE",
                "createdAt" to "2026-12-14T00:00:00Z",
                "activatedAt" to "2026-12-14T00:00:00Z",
            )
        respond(exchange, if (created) 201 else 200, mapper.writeValueAsString(body))
    }

    private fun profile(exchange: HttpExchange) {
        userCalls.incrementAndGet()
        onCall?.invoke()
        if (delayMillis > 0) Thread.sleep(delayMillis)
        if (!authorized(exchange, userDecoder, "user.ai-profile:write")) return
        val failure = userFailures.poll()
        val userId = UUID.fromString(exchange.requestURI.path.substringAfterLast('/'))
        userCallsById.computeIfAbsent(userId) { AtomicInteger() }.incrementAndGet()
        val (status, body) =
            when {
                failure != null -> failure to problem("INTERNAL_ERROR")
                userId in humanUsers -> 409 to problem("USER_ACTOR_KIND_CONFLICT")
                userBodies.isNotEmpty() -> 200 to userBodies.poll()
                else -> upsert(userId, mapper.readTree(exchange.requestBody.readAllBytes()))
            }
        respond(exchange, status, body)
    }

    /** user-service PUT semantics: 201 create, 200 same or higher version, 409 stale or same-version drift. */
    private fun upsert(
        userId: UUID,
        json: JsonNode,
    ): Pair<Int, String> {
        val requested =
            Triple(
                json.path("approvedConfigVersion").asLong(),
                json.path("nickname").asString(),
                json.get("bio")?.takeIf { it.isString }?.asString(),
            )
        var outcome = 200 to ""
        profiles.compute(userId) { _, current ->
            when {
                current == null -> {
                    requested.also { outcome = 201 to "" }
                }

                requested.first < current.first -> {
                    current.also { outcome = 409 to problem("USER_AI_CONFIG_VERSION_STALE") }
                }

                requested.first == current.first && requested != current -> {
                    current.also { outcome = 409 to problem("USER_AI_CONFIG_VERSION_CONFLICT") }
                }

                else -> {
                    requested
                }
            }
        }
        if (outcome.first == 409) return outcome
        val body =
            mapOf(
                "userId" to userId.toString(),
                "actorKind" to "AI",
                "ready" to true,
                "approvedConfigVersion" to requested.first,
                "nickname" to requested.second,
                "bio" to requested.third,
            )
        return outcome.first to mapper.writeValueAsString(body)
    }

    private fun authorized(
        exchange: HttpExchange,
        decoder: org.springframework.security.oauth2.jwt.JwtDecoder,
        scope: String,
    ): Boolean {
        val header = exchange.requestHeaders.getFirst("Authorization").orEmpty()
        val jwt =
            try {
                decoder.decode(header.removePrefix("Bearer "))
            } catch (_: JwtException) {
                null
            }
        return when {
            jwt == null -> {
                false.also {
                    unauthorized.incrementAndGet()
                    respond(exchange, 401, problem("AUTH_UNAUTHENTICATED"))
                }
            }

            scope !in jwt.getClaimAsString("scope").orEmpty().split(' ') -> {
                false.also { respond(exchange, 403, problem("AUTH_INSUFFICIENT_SCOPE")) }
            }

            PlatformTokens.kind(jwt) != TokenKind.SERVICE || jwt.getClaimAsString("client_id") != "svc-ai-agent" -> {
                false.also { respond(exchange, 403, problem("AUTH_FORBIDDEN")) }
            }

            else -> {
                true
            }
        }
    }

    private fun problem(code: String) = """{"type":"about:blank","status":0,"code":"$code","traceId":"t"}"""

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
