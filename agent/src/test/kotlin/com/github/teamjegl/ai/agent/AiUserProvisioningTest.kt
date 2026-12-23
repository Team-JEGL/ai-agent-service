package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.gateway.GatewayInferenceClient
import com.github.teamjegl.ai.agent.gateway.InferenceCall
import com.github.teamjegl.ai.agent.gateway.InferenceResult
import com.github.teamjegl.ai.agent.provisioning.AiUserProvisioner
import com.github.teamjegl.ai.shared.ClientCredentialsTokenProvider
import com.github.teamjegl.ai.shared.PlatformTokens
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestIssuer
import com.github.teamjegl.ai.shared.TestTokenEndpoint
import com.github.teamjegl.ai.shared.TokenSettings
import com.github.teamjegl.common.core.UuidV7Generator
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * AMC-U1 provisioning and the SAS client_credentials provider wired into the running Agent: real token requests
 * to a test token endpoint (private_key_jwt), tokens verified through the test issuer JWKS by auth/user stubs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AgentTestBeans::class)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("TooManyFunctions")
class AiUserProvisioningTest
    @Autowired
    constructor(
        private val provisioner: AiUserProvisioner,
        private val tokens: ServiceTokenProvider,
        private val gatewayClient: GatewayInferenceClient,
        private val clock: TestClock,
        private val mapper: ObjectMapper,
        @LocalServerPort private val port: Int,
    ) {
        private val ids = UuidV7Generator()
        private val http = HttpClient.newHttpClient()
        private val adminToken = TestIssuer.user(ids.next(), "ai.agent:admin", "ai-agent-service", roles = listOf("ADMIN"))

        @BeforeEach
        fun reset() {
            stubs.reset()
            endpoint.reset()
            // Rows left pending by earlier tests must not be picked up by this test's resume worker.
            AgentTestProperties
                .migratorJdbc()
                .sql("UPDATE ai_user_provisioning SET status = 'FAILED' WHERE status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING')")
                .update()
            gatewayStatus.set(200)
            // Client assertions are signed with the application clock; keep it at real time, and past any token
            // cached by an earlier test so each test starts with fresh token requests.
            clock.now = Instant.now().truncatedTo(ChronoUnit.MILLIS).plus(Duration.ofHours(hour.incrementAndGet().toLong()))
        }

        @Test
        fun `the configured provider is the SAS client credentials provider`() {
            assertThat(tokens).isInstanceOf(ClientCredentialsTokenProvider::class.java)
        }

        @Test
        fun `provisioning creates the account then the profile and unblocks agent registration`() {
            val key = "amc-u1:${ids.next()}"

            val response = provision(key)

            assertThat(response.statusCode()).isEqualTo(200)
            val body = json(response)
            assertThat(body["status"].asString()).isEqualTo("READY")
            val userId = UUID.fromString(body["userId"].asString())
            assertThat(stubs.accounts).containsEntry(key, userId)
            assertThat(stubs.profiles[userId]).isEqualTo(Triple(1L, "helper_ai", "Answers questions"))
            assertThat(stubs.authCalls.get()).isEqualTo(1)
            assertThat(stubs.userCalls.get()).isEqualTo(1)
            assertThat(stubs.unauthorized.get()).isZero()

            // A READY key replays without remote calls.
            assertThat(json(provision(key))["userId"].asString()).isEqualTo(userId.toString())
            assertThat(stubs.authCalls.get() + stubs.userCalls.get()).isEqualTo(2)
            assertThat(json(send("GET", "/api/v1/admin/ai/user-provisionings?provisioningKey=${encode(key)}"))["status"].asString())
                .isEqualTo("READY")

            assertThat(register(userId).statusCode()).isEqualTo(201)
        }

        @Test
        fun `an auth failure is recorded and the same request resumes it`() {
            val key = "amc-u1:${ids.next()}"
            stubs.authFailures += 503

            val first = provision(key)

            assertProblem(first, 503, "AI_PROVISIONING_INCOMPLETE")
            assertThat(first.headers().firstValue("Retry-After")).isPresent()
            val pending = status(key)
            assertThat(pending["status"].asString()).isEqualTo("ACCOUNT_PENDING")
            assertThat(pending["attempts"].asInt()).isEqualTo(1)
            assertThat(pending["lastErrorCode"].asString()).isEqualTo("AUTH_STATUS_503")
            assertThat(pending["userId"].isNull).isTrue()

            val resumed = json(provision(key))
            assertThat(resumed["status"].asString()).isEqualTo("READY")
            assertThat(resumed["lastErrorCode"].isNull).isTrue()
            assertThat(stubs.accounts).hasSize(1)
        }

        @Test
        fun `a lost auth response resumes to the same account`() {
            val key = "amc-u1:${ids.next()}"
            stubs.authLostResponses += 502

            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            val resumed = json(provision(key))

            assertThat(UUID.fromString(resumed["userId"].asString())).isEqualTo(stubs.accounts[key])
            assertThat(stubs.accounts).hasSize(1)
            assertThat(stubs.authCalls.get()).isEqualTo(2)
        }

        @Test
        fun `a profile failure keeps the account, blocks registration and the resume worker finishes it`() {
            val key = "amc-u1:${ids.next()}"
            stubs.userFailures += 500

            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            val pending = status(key)
            assertThat(pending["status"].asString()).isEqualTo("PROFILE_PENDING")
            assertThat(pending["lastErrorCode"].asString()).isEqualTo("USER_STATUS_500")
            val userId = UUID.fromString(pending["userId"].asString())
            // Execution stays blocked until the profile is ready.
            assertProblem(register(userId), 409, "AI_USER_NOT_PROVISIONED")

            // Not due yet: the worker leaves it alone.
            assertThat(provisioner.resumeDue()).isZero()
            clock.advance(Duration.ofSeconds(11))
            assertThat(provisioner.resumeDue()).isEqualTo(1)

            assertThat(status(key)["status"].asString()).isEqualTo("READY")
            assertThat(stubs.authCalls.get()).isEqualTo(1)
            assertThat(stubs.userCalls.get()).isEqualTo(2)
            assertThat(register(userId).statusCode()).isEqualTo(201)
        }

        @Test
        fun `retries back off exponentially`() {
            val key = "amc-u1:${ids.next()}"
            repeat(3) { stubs.authFailures += 503 }

            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            val firstWait = Duration.between(clock.instant(), Instant.parse(status(key)["nextAttemptAt"].asString()))
            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            val secondWait = Duration.between(clock.instant(), Instant.parse(status(key)["nextAttemptAt"].asString()))

            assertThat(firstWait).isEqualTo(Duration.ofSeconds(10))
            assertThat(secondWait).isEqualTo(Duration.ofSeconds(20))
        }

        @Test
        fun `token issuance failure fails closed without calling auth or user, then recovers`(output: CapturedOutput) {
            val key = "amc-u1:${ids.next()}"
            endpoint.failStatus = 503

            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")

            assertThat(status(key)["lastErrorCode"].asString()).isEqualTo("SERVICE_TOKEN_UNAVAILABLE")
            assertThat(stubs.authCalls.get() + stubs.userCalls.get()).isZero()

            endpoint.failStatus = null
            clock.advance(Duration.ofSeconds(11))
            assertThat(provisioner.resumeDue()).isEqualTo(1)
            assertThat(status(key)["status"].asString()).isEqualTo("READY")
            assertThat(output.all).contains("SERVICE_TOKEN_UNAVAILABLE").doesNotContain(TestTokenEndpoint.SECRET_MARKER)
            endpoint.issuedTokens().forEach { assertThat(output.all).doesNotContain(it) }
        }

        @Test
        fun `an expired token is replaced before the next call`() {
            provision("amc-u1:${ids.next()}")
            val issued = endpoint.requests.get()
            assertThat(issued).isEqualTo(2)

            // Within the token lifetime the cached tokens are reused.
            clock.advance(Duration.ofMinutes(3))
            provision("amc-u1:${ids.next()}")
            assertThat(endpoint.requests.get()).isEqualTo(issued)

            // Past the refresh point (60 s before expiry) new tokens are requested and accepted.
            clock.advance(Duration.ofMinutes(2))
            assertThat(json(provision("amc-u1:${ids.next()}"))["status"].asString()).isEqualTo("READY")
            assertThat(endpoint.requests.get()).isEqualTo(issued + 2)
            assertThat(stubs.unauthorized.get()).isZero()
        }

        @Test
        fun `concurrent requests for one key create one account with one token per audience`() {
            val key = "amc-u1:${ids.next()}"
            stubs.delayMillis = 100
            endpoint.delayMillis = 200
            val start = CountDownLatch(1)

            val results =
                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    val futures =
                        (1..8).map {
                            executor.submit(
                                Callable {
                                    start.await()
                                    provision(key)
                                },
                            )
                        }
                    start.countDown()
                    futures.map { it.get() }
                }

            assertThat(results.map { it.statusCode() }).containsOnly(200)
            assertThat(results.map { json(it)["userId"].asString() }.toSet()).hasSize(1)
            assertThat(stubs.accounts).hasSize(1)
            assertThat(stubs.profiles).hasSize(1)
            assertThat(endpoint.requests.get()).isEqualTo(2)
        }

        @Test
        fun `a key reused with another profile and a permanent refusal are rejected`() {
            val key = "amc-u1:${ids.next()}"
            provision(key)
            assertProblem(provision(key, nickname = "other_ai"), 409, "AI_PROVISIONING_KEY_CONFLICT")

            val human = "amc-u1:${ids.next()}"
            stubs.authLostResponses += 503
            assertProblem(provision(human), 503, "AI_PROVISIONING_INCOMPLETE")
            stubs.humanUsers += stubs.accounts.getValue(human)
            assertProblem(provision(human), 409, "AI_PROVISIONING_REJECTED")
            val failed = status(human)
            assertThat(failed["status"].asString()).isEqualTo("FAILED")
            assertThat(failed["lastErrorCode"].asString()).isEqualTo("USER_ACTOR_KIND_CONFLICT")

            // FAILED keys are terminal: neither the worker nor a retry calls the services again.
            val calls = stubs.authCalls.get() + stubs.userCalls.get()
            clock.advance(Duration.ofHours(1))
            assertThat(provisioner.resumeDue()).isZero()
            assertProblem(provision(human), 409, "AI_PROVISIONING_REJECTED")
            assertThat(stubs.authCalls.get() + stubs.userCalls.get()).isEqualTo(calls)
        }

        @Test
        fun `requests are validated and require the admin scope`() {
            val bad =
                send(
                    "POST",
                    "/api/v1/admin/ai/user-provisionings",
                    """{"provisioningKey":"bad key","approvedConfigVersion":0,"nickname":"x","bio":5,"extra":1}""",
                )
            assertProblem(bad, 400, "VALIDATION_FAILED")
            val errors = json(bad)["errors"]
            assertThat((0 until errors.size()).map { errors[it]["pointer"].asString() })
                .containsExactlyInAnyOrder("/provisioningKey", "/approvedConfigVersion", "/nickname", "/bio", "/extra")
            assertProblem(send("GET", "/api/v1/admin/ai/user-provisionings?provisioningKey=missing"), 404, "RESOURCE_NOT_FOUND")
            assertProblem(send("GET", "/api/v1/admin/ai/user-provisionings?provisioningKey=bad%20key"), 404, "RESOURCE_NOT_FOUND")
            assertProblem(send("POST", "/api/v1/admin/ai/user-provisionings", "{}", token = null), 401, "AUTH_UNAUTHENTICATED")
            val gateway = TestIssuer.service("svc-ai-gateway", "ai.task:read", "ai-agent-service")
            assertProblem(send("POST", "/api/v1/admin/ai/user-provisionings", "{}", token = gateway), 403, "AUTH_INSUFFICIENT_SCOPE")
            assertThat(stubs.authCalls.get()).isZero()
        }

        @Test
        fun `gateway calls carry a verified svc-ai-agent token and a rejected token is replaced`() {
            val call = InferenceCall(ids.next(), "ai-agent.action", "mock:fixture-v1", "hi", ids.next(), clock.instant().plusSeconds(30))

            assertThat(gatewayClient.infer(call)).isInstanceOf(InferenceResult.Completed::class.java)
            assertThat(gatewayVerified.get()).isEqualTo(1)
            val issued = endpoint.requests.get()

            gatewayStatus.set(401)
            assertThat(gatewayClient.infer(call)).isEqualTo(InferenceResult.Failed(401, "AUTH_UNAUTHENTICATED"))
            gatewayStatus.set(200)
            assertThat(gatewayClient.infer(call)).isInstanceOf(InferenceResult.Completed::class.java)
            assertThat(endpoint.requests.get()).isEqualTo(issued + 1)
        }

        @Test
        fun `svc-ai-gateway tokens from the SAS provider pass the permit endpoint authorization`() {
            val gatewayTokens =
                ClientCredentialsTokenProvider(
                    clientId = "svc-ai-gateway",
                    key = gatewayEndpoint.clientKey,
                    tokenUri = URI.create(gatewayEndpoint.tokenUri),
                    assertionAudience = TestIssuer.issuer + "/oauth2/token",
                    scopes = mapOf("ai-agent-service" to "ai.task:read"),
                    clock = clock,
                )
            val path = "/api/v1/internal/ai/tasks/${ids.next()}/inference-permit?featureKey=x"

            // Authorized: the unknown task is reported as 404 rather than refused with 401/403.
            assertProblem(send("GET", path, token = gatewayTokens.token("ai-agent-service")), 404, "RESOURCE_NOT_FOUND")
            // A token minted for the Gateway audience is not accepted here, and the Agent's own client is no permit caller.
            assertProblem(send("GET", path, token = tokens.token("ai-gateway")), 401, "AUTH_UNAUTHENTICATED")
            val agentClient = TestIssuer.service("svc-ai-agent", "ai.task:read", "ai-agent-service")
            assertProblem(send("GET", path, token = agentClient), 403, "AUTH_FORBIDDEN")
        }

        private fun provision(
            key: String,
            nickname: String = "helper_ai",
        ) = send(
            "POST",
            "/api/v1/admin/ai/user-provisionings",
            mapper.writeValueAsString(
                mapOf("provisioningKey" to key, "approvedConfigVersion" to 1, "nickname" to nickname, "bio" to "Answers questions"),
            ),
        )

        private fun status(key: String) = json(send("GET", "/api/v1/admin/ai/user-provisionings?provisioningKey=${encode(key)}"))

        private fun register(userId: UUID): HttpResponse<String> {
            val from = clock.instant().minusSeconds(60)
            val until = clock.instant().plus(Duration.ofDays(1))
            return send(
                "POST",
                "/api/v1/admin/ai/agents",
                """{"userId":"$userId","configVersion":1,"activeFrom":"$from","activeUntil":"$until"}""",
            )
        }

        private fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8)

        private fun send(
            method: String,
            path: String,
            body: String? = null,
            token: String? = adminToken,
        ): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
            token?.let { builder.header("Authorization", "Bearer $it") }
            builder.header("Content-Type", "application/json")
            builder.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body())

        private fun assertProblem(
            response: HttpResponse<String>,
            status: Int,
            code: String,
        ) {
            assertThat(response.statusCode()).isEqualTo(status)
            assertThat(json(response)["code"].asString()).isEqualTo(code)
        }

        companion object {
            private val stubs = IdentityStubs()
            private val endpoint = TestTokenEndpoint("svc-ai-agent")
            private val gatewayEndpoint = TestTokenEndpoint("svc-ai-gateway")
            private val hour = AtomicInteger()
            private val gatewayStatus = AtomicInteger(200)
            private val gatewayVerified = AtomicInteger()
            private val gatewayDecoder = PlatformTokens.decoder(TokenSettings(TestIssuer.issuer, TestIssuer.jwks, "ai-gateway"))

            /** A Gateway stand-in that verifies the bearer token like the Gateway's resource server. */
            private val gateway =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/api/v1/internal/ai/inferences") { exchange ->
                        exchange.use {
                            val token =
                                it.requestHeaders
                                    .getFirst("Authorization")
                                    .orEmpty()
                                    .removePrefix("Bearer ")
                            val jwt = runCatching { gatewayDecoder.decode(token) }.getOrNull()
                            val accepted =
                                jwt != null && jwt.getClaimAsString("client_id") == "svc-ai-agent" &&
                                    jwt.getClaimAsString("scope") == "ai.inference:invoke"
                            val status = if (accepted) gatewayStatus.get() else 401
                            if (status == 200) gatewayVerified.incrementAndGet()
                            val body =
                                if (status == 200) {
                                    """{"inferenceId":"${UuidV7Generator().next()}","output":"Mock inference completed."}"""
                                } else {
                                    """{"code":"AUTH_UNAUTHENTICATED"}"""
                                }
                            val bytes = body.toByteArray()
                            it.sendResponseHeaders(status, bytes.size.toLong())
                            it.responseBody.use { out -> out.write(bytes) }
                        }
                    }
                    start()
                }

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                AgentTestProperties.register(registry)
                val directory = Files.createTempDirectory("ai-agent-client")
                registry.add("ai.agent.service-client.jwk") { endpoint.writeClientJwk(directory).toString() }
                registry.add("ai.agent.service-client.token-uri") { endpoint.tokenUri }
                registry.add("ai.agent.provisioning.auth-base-url") { stubs.baseUrl }
                registry.add("ai.agent.provisioning.user-base-url") { stubs.baseUrl }
                registry.add("ai.agent.provisioning.resume-delay-ms") { 3_600_000 }
                registry.add("ai.agent.gateway.base-url") { "http://127.0.0.1:${gateway.address.port}" }
            }

            @JvmStatic
            @AfterAll
            fun close() {
                stubs.close()
                endpoint.close()
                gatewayEndpoint.close()
                gateway.stop(0)
            }
        }
    }
