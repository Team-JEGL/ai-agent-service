package com.github.teamjegl.ai.shared

import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.security.oauth2.jwt.JwtException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.PrivateKey
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@ExtendWith(OutputCaptureExtension::class)
class ClientCredentialsTokenProviderTest {
    private val clock = TestClock(Instant.now())

    @BeforeEach
    fun reset() = endpoint.reset()

    private fun provider(
        scopes: Map<String, String> = AI_AGENT_SCOPES,
        backoff: Duration = Duration.ofSeconds(5),
    ) = ClientCredentialsTokenProvider(
        clientId = CLIENT,
        key = endpoint.clientKey,
        tokenUri = URI.create(endpoint.tokenUri),
        assertionAudience = TestIssuer.issuer + "/oauth2/token",
        scopes = scopes,
        clock = clock,
        refreshSkew = Duration.ofSeconds(60),
        failureBackoff = backoff,
    )

    @Test
    fun `issued tokens verify at the resource server through the test issuer JWKS`() {
        val tokens = provider()
        val decoder = PlatformTokens.decoder(TokenSettings(TestIssuer.issuer, TestIssuer.jwks, "ai-gateway"))

        val jwt = decoder.decode(tokens.token("ai-gateway"))

        assertThat(PlatformTokens.kind(jwt)).isEqualTo(TokenKind.SERVICE)
        assertThat(jwt.getClaimAsString("client_id")).isEqualTo(CLIENT)
        assertThat(jwt.getClaimAsString("scope")).isEqualTo("ai.inference:invoke")
        // A token for one audience is not accepted by another resource server.
        val userService = PlatformTokens.decoder(TokenSettings(TestIssuer.issuer, TestIssuer.jwks, "user-service"))
        assertThatThrownBy { userService.decode(tokens.token("ai-gateway")) }.isInstanceOf(JwtException::class.java)
        assertThat(userService.decode(tokens.token("user-service")).getClaimAsString("scope")).isEqualTo("user.ai-profile:write")
    }

    @Test
    fun `a cached token is reused until the refresh point and replaced before it expires`() {
        val tokens = provider()
        endpoint.lifetimeSeconds = 300

        val first = tokens.token("ai-gateway")
        clock.advance(Duration.ofSeconds(239))
        assertThat(tokens.token("ai-gateway")).isEqualTo(first)
        assertThat(endpoint.requests.get()).isEqualTo(1)

        // 60 seconds before expiry the next call obtains a new token.
        clock.advance(Duration.ofSeconds(1))
        val second = tokens.token("ai-gateway")
        assertThat(second).isNotEqualTo(first)
        assertThat(endpoint.requests.get()).isEqualTo(2)
    }

    @Test
    fun `short-lived tokens refresh at half their lifetime`() {
        val tokens = provider()
        endpoint.lifetimeSeconds = 60

        val first = tokens.token("ai-gateway")
        clock.advance(Duration.ofSeconds(29))
        assertThat(tokens.token("ai-gateway")).isEqualTo(first)
        clock.advance(Duration.ofSeconds(1))
        assertThat(tokens.token("ai-gateway")).isNotEqualTo(first)
    }

    @Test
    fun `an expired token is never served`() {
        val tokens = provider()
        tokens.token("ai-gateway")
        clock.advance(Duration.ofMinutes(10))
        endpoint.failStatus = 503

        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
    }

    @Test
    fun `audiences have separate tokens and an unknown audience fails closed without a request`() {
        val tokens = provider()

        val gateway = tokens.token("ai-gateway")
        val auth = tokens.token("auth-service")

        assertThat(gateway).isNotEqualTo(auth)
        assertThatThrownBy { tokens.token("social-service") }.isInstanceOf(ServiceTokenUnavailable::class.java)
        assertThat(endpoint.attempts.get()).isEqualTo(2)
    }

    @Test
    fun `concurrent callers share one token request`() {
        val tokens = provider()
        endpoint.delayMillis = 300
        val callers = 32
        val start = CountDownLatch(1)
        val pool = Executors.newVirtualThreadPerTaskExecutor()

        val results =
            pool.use { executor ->
                val futures =
                    (1..callers).map {
                        executor.submit(
                            Callable {
                                start.await()
                                tokens.token("ai-gateway")
                            },
                        )
                    }
                start.countDown()
                futures.map { it.get() }
            }

        assertThat(results.toSet()).hasSize(1)
        assertThat(endpoint.attempts.get()).isEqualTo(1)
    }

    @Test
    fun `concurrent refresh after expiry also issues once`() {
        val tokens = provider()
        val first = tokens.token("ai-gateway")
        clock.advance(Duration.ofMinutes(10))
        endpoint.delayMillis = 200
        val start = CountDownLatch(1)

        val results =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val futures =
                    (1..16).map {
                        executor.submit(
                            Callable {
                                start.await()
                                tokens.token("ai-gateway")
                            },
                        )
                    }
                start.countDown()
                futures.map { it.get() }
            }

        assertThat(results.toSet()).hasSize(1).doesNotContain(first)
        assertThat(endpoint.requests.get()).isEqualTo(2)
    }

    @Test
    fun `issuance failure fails closed, backs off and recovers`(output: CapturedOutput) {
        val tokens = provider(backoff = Duration.ofSeconds(5))
        endpoint.failStatus = 500

        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
        // Within the backoff the endpoint is not asked again.
        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
        assertThat(endpoint.attempts.get()).isEqualTo(1)

        endpoint.failStatus = null
        clock.advance(Duration.ofSeconds(5))
        val token = tokens.token("ai-gateway")

        assertThat(token).isNotBlank()
        assertThat(output.all).contains("Service token request failed").contains("TOKEN_ENDPOINT_STATUS_500")
        assertThat(output.all).doesNotContain(TestTokenEndpoint.SECRET_MARKER).doesNotContain(token)
    }

    @Test
    fun `a failed refresh keeps serving a token that is still valid`() {
        val tokens = provider()
        val first = tokens.token("ai-gateway")
        clock.advance(Duration.ofSeconds(250))
        endpoint.failStatus = 503

        assertThat(tokens.token("ai-gateway")).isEqualTo(first)
        clock.advance(Duration.ofSeconds(46))
        // Fewer than 5 seconds remain: refused rather than sent to expire in flight.
        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
    }

    @Test
    fun `an unreachable token endpoint fails closed`() {
        val tokens =
            ClientCredentialsTokenProvider(
                clientId = CLIENT,
                key = endpoint.clientKey,
                tokenUri = URI.create("http://127.0.0.1:1/oauth2/token"),
                assertionAudience = TestIssuer.issuer + "/oauth2/token",
                scopes = AI_AGENT_SCOPES,
                clock = clock,
                timeout = Duration.ofSeconds(1),
            )

        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
    }

    @Test
    fun `unusable responses are refused without caching`() {
        val bodies =
            listOf(
                """{"access_token":"a b","token_type":"Bearer","expires_in":300}""",
                """{"access_token":"abc","token_type":"MAC","expires_in":300}""",
                """{"access_token":"abc","token_type":"Bearer"}""",
                """{"access_token":"abc","token_type":"Bearer","expires_in":0}""",
                """{"access_token":"abc","token_type":"Bearer","expires_in":300,"scope":"other"}""",
                """{"token_type":"Bearer","expires_in":300}""",
                """not json abc""",
                """{"access_token":"${"a".repeat(70_000)}","token_type":"Bearer","expires_in":300}""",
            )
        bodies.forEach { body ->
            val tokens = provider(backoff = Duration.ZERO)
            endpoint.rawBody = body
            assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
        }
        endpoint.rawBody = """{"access_token":"abc.def-_~+/=","token_type":"bearer","expires_in":300}"""
        assertThat(provider().token("ai-gateway")).isEqualTo("abc.def-_~+/=")
    }

    @Test
    fun `invalidate drops only the rejected token`() {
        val tokens = provider()
        val first = tokens.token("ai-gateway")

        tokens.invalidate("ai-gateway", "some-other-token")
        assertThat(tokens.token("ai-gateway")).isEqualTo(first)

        clock.advance(Duration.ofSeconds(30))
        tokens.invalidate("ai-gateway", first)
        tokens.invalidate("unknown", first)
        assertThat(tokens.token("ai-gateway")).isNotEqualTo(first)
    }

    @Test
    fun `repeated rejections replace a token at most once per reissue interval`(output: CapturedOutput) {
        val tokens = provider()
        val first = tokens.token("ai-gateway")

        // Rejected right after issue: no new token request until 30 s after the first was issued.
        tokens.invalidate("ai-gateway", first)
        repeat(5) { assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java) }
        assertThat(endpoint.attempts.get()).isEqualTo(1)

        clock.advance(Duration.ofSeconds(30))
        val second = tokens.token("ai-gateway")
        assertThat(second).isNotEqualTo(first)
        assertThat(endpoint.attempts.get()).isEqualTo(2)

        // The replacement is rejected too: again at most one request in the next interval.
        tokens.invalidate("ai-gateway", second)
        clock.advance(Duration.ofSeconds(29))
        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
        clock.advance(Duration.ofSeconds(1))
        assertThat(tokens.token("ai-gateway")).isNotIn(first, second)
        assertThat(endpoint.attempts.get()).isEqualTo(3)
        assertThat(output.all).contains("Service token rejected by a resource server").doesNotContain(first).doesNotContain(second)
    }

    @Test
    fun `a response body that breaks off fails closed and starts the backoff`(output: CapturedOutput) {
        BrokenBodyServer().use { server ->
            val tokens =
                ClientCredentialsTokenProvider(
                    clientId = CLIENT,
                    key = endpoint.clientKey,
                    tokenUri = URI.create(server.uri),
                    assertionAudience = TestIssuer.issuer + "/oauth2/token",
                    scopes = AI_AGENT_SCOPES,
                    clock = clock,
                    failureBackoff = Duration.ofSeconds(5),
                )

            val started = System.nanoTime()
            assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
            // Fails on the broken connection, not by waiting out the timeout.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4))
            // Within the backoff the endpoint is not asked again.
            assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
            assertThat(server.connections.get()).isEqualTo(1)
            assertThat(output.all).contains("TOKEN_ENDPOINT_UNREACHABLE").doesNotContain(BrokenBodyServer.PARTIAL)

            clock.advance(Duration.ofSeconds(5))
            assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
            assertThat(server.connections.get()).isEqualTo(2)
        }
    }

    @Test
    fun `a stalled response body is cut off by the request timeout`(output: CapturedOutput) {
        val tokens =
            ClientCredentialsTokenProvider(
                clientId = CLIENT,
                key = endpoint.clientKey,
                tokenUri = URI.create(endpoint.tokenUri),
                assertionAudience = TestIssuer.issuer + "/oauth2/token",
                scopes = AI_AGENT_SCOPES,
                clock = clock,
                timeout = Duration.ofMillis(500),
            )
        endpoint.stallResponses.set(1)
        endpoint.stallMillis = 5_000

        val started = System.nanoTime()
        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3))
        assertThat(output.all).contains("TOKEN_ENDPOINT_TIMEOUT")
    }

    @Test
    fun `a wrong client key is rejected by the endpoint`() {
        val tokens =
            ClientCredentialsTokenProvider(
                clientId = CLIENT,
                key = RSAKeyGenerator(2048).keyID(endpoint.clientKey.keyID).generate(),
                tokenUri = URI.create(endpoint.tokenUri),
                assertionAudience = TestIssuer.issuer + "/oauth2/token",
                scopes = AI_AGENT_SCOPES,
                clock = clock,
            )

        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
        assertThat(endpoint.requests.get()).isZero()
    }

    @Test
    fun `a client assertion that cannot be signed fails closed with a fixed code and starts the backoff`(output: CapturedOutput) {
        // A private key the RSA signer refuses (as an HSM or keystore handle without signing support would).
        val unusable =
            object : PrivateKey {
                override fun getAlgorithm() = "RSA"

                override fun getFormat(): String? = null

                override fun getEncoded(): ByteArray? = null
            }
        val key =
            RSAKey
                .Builder(endpoint.clientKey.toRSAPublicKey())
                .privateKey(unusable)
                .keyID(endpoint.clientKey.keyID)
                .build()
        val tokens =
            ClientCredentialsTokenProvider(
                clientId = CLIENT,
                key = key,
                tokenUri = URI.create(endpoint.tokenUri),
                assertionAudience = TestIssuer.issuer + "/oauth2/token",
                scopes = AI_AGENT_SCOPES,
                clock = clock,
                failureBackoff = Duration.ofSeconds(5),
            )

        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
        assertThatThrownBy { tokens.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)

        // Nothing was sent, and only the fixed reason code is logged — not the signer's message about the key.
        assertThat(endpoint.attempts.get()).isZero()
        assertThat(output.all).contains("reason=CLIENT_ASSERTION_FAILED").doesNotContain("Invalid private RSA key")
        assertThat(output.all.split("reason=CLIENT_ASSERTION_FAILED")).hasSize(2)
    }

    @Test
    fun `properties without a key keep the service fail-closed`(
        @TempDir directory: Path,
    ) {
        val unconfigured = ClientCredentialsTokenProvider.from(ServiceClientProperties(clientId = CLIENT), TestIssuer.issuer, clock)
        assertThat(unconfigured).isSameAs(ServiceTokenProvider.UNCONFIGURED)
        assertThatThrownBy { unconfigured.token("ai-gateway") }.isInstanceOf(ServiceTokenUnavailable::class.java)
        unconfigured.invalidate("ai-gateway", "x")

        val properties =
            ServiceClientProperties(
                clientId = CLIENT,
                jwk = endpoint.writeClientJwk(directory).toString(),
                tokenUri = endpoint.tokenUri,
                scopes = AI_AGENT_SCOPES,
            )
        val configured = ClientCredentialsTokenProvider.from(properties, TestIssuer.issuer + "/", clock)
        assertThat(configured.token("auth-service")).isNotBlank()
        assertThat(configured.toString()).contains(CLIENT).doesNotContain("abc")
        assertThat(properties.toString()).doesNotContain(directory.toString())
    }

    @Test
    fun `invalid client keys and settings are refused at startup`(
        @TempDir directory: Path,
    ) {
        val publicOnly = Files.writeString(directory.resolve("public.json"), endpoint.clientKey.toPublicJWK().toJSONString())
        val garbage = Files.writeString(directory.resolve("garbage.json"), "{}")
        val base = ServiceClientProperties(clientId = CLIENT, scopes = AI_AGENT_SCOPES)

        assertThatThrownBy { ClientCredentialsTokenProvider.from(base.copy(jwk = publicOnly.toString()), TestIssuer.issuer, clock) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ClientCredentialsTokenProvider.from(base.copy(jwk = garbage.toString()), TestIssuer.issuer, clock) }
            .isInstanceOf(IllegalArgumentException::class.java)
        val jwk = endpoint.writeClientJwk(directory).toString()
        assertThatThrownBy {
            ClientCredentialsTokenProvider.from(base.copy(jwk = jwk, scopes = emptyMap()), TestIssuer.issuer, clock)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            ClientCredentialsTokenProvider.from(base.copy(jwk = jwk, tokenUri = "http://user:pw@host/t"), TestIssuer.issuer, clock)
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    companion object {
        const val CLIENT = "svc-ai-agent"
        val AI_AGENT_SCOPES =
            mapOf(
                "ai-gateway" to "ai.inference:invoke",
                "auth-service" to "auth.ai-account:provision",
                "user-service" to "user.ai-profile:write",
            )
        private val endpoint = TestTokenEndpoint(CLIENT)

        @JvmStatic
        @AfterAll
        fun close() = endpoint.close()
    }
}

/** Answers every connection with a 200 whose body breaks off: half the announced bytes, then the socket closes. */
private class BrokenBodyServer : AutoCloseable {
    private val socket = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
    val connections = AtomicInteger()
    val uri = "http://127.0.0.1:${socket.localPort}/oauth2/token"

    init {
        Thread.ofVirtual().start {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                client.use { connection ->
                    connection.soTimeout = 2_000
                    readRequest(connection.getInputStream())
                    val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1000\r\n\r\n"
                    connection.getOutputStream().apply {
                        write((head + PARTIAL).toByteArray())
                        flush()
                    }
                }
            }
        }
    }

    /** Reads the request head and its Content-Length body so the client is never cut off while sending. */
    private fun readRequest(input: InputStream) {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) return
            head.append(next.toChar())
        }
        val length =
            head
                .lines()
                .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toIntOrNull() ?: 0
        input.readNBytes(length)
    }

    override fun close() = socket.close()

    companion object {
        const val PARTIAL = "{\"access_token\":\"partial-body-marker"
    }
}
