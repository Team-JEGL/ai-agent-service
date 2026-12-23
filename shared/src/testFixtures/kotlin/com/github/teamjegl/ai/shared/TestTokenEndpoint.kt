package com.github.teamjegl.ai.shared

import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A test SAS token endpoint (`<issuer>/oauth2/token`) for one `private_key_jwt` client. It verifies the client
 * assertion against the client's public key and issues service tokens signed by [TestIssuer], so resource
 * servers verify them through the [TestIssuer] JWKS. Never use outside tests.
 */
class TestTokenEndpoint(
    val clientId: String,
    private val scopes: Map<String, String> = AI_SCOPES,
) : AutoCloseable {
    /** The client's key pair. The private half goes to the provider; this endpoint keeps the public half. */
    val clientKey: RSAKey = RSAKeyGenerator(2048).keyID("$clientId-key").generate()
    private val seenAssertions = Collections.synchronizedSet(mutableSetOf<String>())
    private val issued = Collections.synchronizedList(mutableListOf<String>())

    /** Accepted token requests (rejected requests are counted in [attempts]). */
    val requests = AtomicInteger()
    val attempts = AtomicInteger()

    /** When set, every request gets this status with an error body that must never be logged. */
    @Volatile var failStatus: Int? = null

    /** When set, the endpoint answers 200 with this raw body. */
    @Volatile var rawBody: String? = null

    @Volatile var lifetimeSeconds: Long = DEFAULT_LIFETIME_SECONDS

    @Volatile var delayMillis: Long = 0

    /** The next this-many 200 answers send their headers and half their body, then stall for [stallMillis]. */
    val stallResponses = AtomicInteger()

    @Volatile var stallMillis: Long = DEFAULT_STALL_MILLIS

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newVirtualThreadPerTaskExecutor()
            createContext("/oauth2/token") { exchange -> exchange.use { handle(it) } }
            start()
        }

    val tokenUri = "http://127.0.0.1:${server.address.port}/oauth2/token"

    /** Every access token handed out, so tests can prove none of them reached logs. */
    fun issuedTokens(): List<String> = synchronized(issued) { issued.toList() }

    /** Writes the client's private JWK to [directory] and returns the file, as a mounted secret would be. */
    fun writeClientJwk(directory: Path): Path = Files.writeString(directory.resolve("$clientId.jwk.json"), clientKey.toJSONString())

    fun reset() {
        failStatus = null
        rawBody = null
        lifetimeSeconds = DEFAULT_LIFETIME_SECONDS
        delayMillis = 0
        stallResponses.set(0)
        stallMillis = DEFAULT_STALL_MILLIS
        requests.set(0)
        attempts.set(0)
    }

    override fun close() = server.stop(0)

    private fun handle(exchange: HttpExchange) {
        attempts.incrementAndGet()
        if (delayMillis > 0) Thread.sleep(delayMillis)
        val form = parse(String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8))
        val fail = failStatus
        val raw = rawBody
        when {
            exchange.requestMethod != "POST" -> respond(exchange, 405, "{}")
            fail != null -> respond(exchange, fail, """{"error":"server_error","leak":"$SECRET_MARKER"}""")
            !validClient(form) -> respond(exchange, 401, """{"error":"invalid_client"}""")
            raw != null -> respond(exchange, 200, raw).also { requests.incrementAndGet() }
            else -> issue(exchange, form["scope"].orEmpty())
        }
    }

    private fun issue(
        exchange: HttpExchange,
        scope: String,
    ) {
        val audience = scopes[scope] ?: return respond(exchange, 400, """{"error":"invalid_scope"}""")
        val now = Instant.now().epochSecond
        val token =
            TestIssuer.service(clientId, scope, audience, mapOf("iat" to now, "exp" to now + lifetimeSeconds))
        issued += token
        requests.incrementAndGet()
        respond(
            exchange,
            200,
            """{"access_token":"$token","token_type":"Bearer","expires_in":$lifetimeSeconds,"scope":"$scope"}""",
        )
    }

    private fun validClient(form: Map<String, String>): Boolean {
        val assertion = form["client_assertion"] ?: return false
        val jwt = runCatching { SignedJWT.parse(assertion) }.getOrNull() ?: return false
        val claims = jwt.jwtClaimsSet
        val now = Instant.now()
        return form["grant_type"] == "client_credentials" &&
            form["client_id"] == clientId &&
            form["client_assertion_type"] == "urn:ietf:params:oauth:client-assertion-type:jwt-bearer" &&
            jwt.header.keyID == clientKey.keyID &&
            jwt.verify(RSASSAVerifier(clientKey.toRSAPublicKey())) &&
            claims.issuer == clientId && claims.subject == clientId &&
            claims.audience == listOf(TestIssuer.issuer + "/oauth2/token") &&
            claims.expirationTime.toInstant().isAfter(now) &&
            seenAssertions.add(claims.jwtid)
    }

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        val stall = status == 200 && stallResponses.getAndUpdate { maxOf(0, it - 1) } > 0
        if (!stall) {
            exchange.responseBody.use { it.write(bytes) }
            return
        }
        // Announce the full length, send part of it, then stall.
        exchange.responseBody.write(bytes, 0, bytes.size / 2)
        exchange.responseBody.flush()
        Thread.sleep(stallMillis)
        runCatching { exchange.responseBody.close() }
    }

    private fun parse(body: String): Map<String, String> =
        body
            .split('&')
            .filter { it.contains('=') }
            .associate { pair ->
                val (name, value) = pair.split('=', limit = 2)
                URLDecoder.decode(name, StandardCharsets.UTF_8) to URLDecoder.decode(value, StandardCharsets.UTF_8)
            }

    companion object {
        const val DEFAULT_LIFETIME_SECONDS = 300L
        const val DEFAULT_STALL_MILLIS = 3_000L

        /** Scope → audience, as registered for the AI clients in auth-service (D-V41-42·43). */
        val AI_SCOPES =
            mapOf(
                "ai.inference:invoke" to "ai-gateway",
                "auth.ai-account:provision" to "auth-service",
                "user.ai-profile:write" to "user-service",
                "ai.task:read" to "ai-agent-service",
            )

        /** Appears only in error bodies; finding it in logs means a body leaked. */
        const val SECRET_MARKER = "error-body-must-not-be-logged"
    }
}
