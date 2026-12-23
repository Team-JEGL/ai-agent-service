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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
                .sql(
                    "UPDATE ai_user_provisioning SET status = 'FAILED', failed_step = 'ACCOUNT' " +
                        "WHERE status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING')",
                ).update()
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
        fun `concurrent requests for one key are processed once and the others are told it is in progress`() {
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

            // Whoever holds the key works on it; a request arriving meanwhile gets 503 IN_PROGRESS and calls nothing,
            // one arriving after it finished sees READY.
            assertThat(results.map { it.statusCode() }).containsOnly(200, 503).contains(200)
            results.filter { it.statusCode() == 503 }.forEach {
                assertThat(json(it)["code"].asString()).isEqualTo("AI_PROVISIONING_IN_PROGRESS")
                assertThat(it.headers().firstValue("Retry-After")).isPresent()
            }
            assertThat(stubs.authCalls.get()).isEqualTo(1)
            assertThat(stubs.userCalls.get()).isEqualTo(1)
            assertThat(endpoint.requests.get()).isEqualTo(2)
            assertThat(json(provision(key))["status"].asString()).isEqualTo("READY")
            assertThat(stubs.accounts).hasSize(1)
            assertThat(stubs.profiles).hasSize(1)
        }

        @Test
        fun `a repeated request does not touch a key the resume worker is working on, and vice versa`() {
            val key = "amc-u1:${ids.next()}"
            // The admin request holds the key during its auth call: the worker leaves it alone though it is due.
            val leasedByWorker = AtomicInteger(-1)
            stubs.onCall = { if (leasedByWorker.get() < 0) leasedByWorker.set(provisioner.resumeDue()) }
            stubs.authFailures += 503
            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            assertThat(leasedByWorker.get()).isZero()

            // The worker holds the key during its auth call: a repeated admin request is answered without calls.
            clock.advance(Duration.ofSeconds(11))
            val duringWorker = AtomicReference<HttpResponse<String>>()
            stubs.onCall = { if (duringWorker.get() == null) duringWorker.set(provision(key)) }
            assertThat(provisioner.resumeDue()).isEqualTo(1)

            assertProblem(duringWorker.get(), 503, "AI_PROVISIONING_IN_PROGRESS")
            assertThat(duringWorker.get().headers().firstValue("Retry-After")).isPresent()
            assertThat(status(key)["status"].asString()).isEqualTo("READY")
            assertThat(stubs.authCalls.get()).isEqualTo(2)
            assertThat(stubs.userCalls.get()).isEqualTo(1)
        }

        @Test
        fun `a caller whose lease ran out cannot overwrite the next owner's progress`(output: CapturedOutput) {
            val key = "amc-u1:${ids.next()}"
            stubs.authFailures += 503
            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            clock.advance(Duration.ofSeconds(11))
            // The worker's auth call outlives its lease; meanwhile an admin request takes the key over and finishes.
            val takeover = AtomicReference<HttpResponse<String>>()
            val first = AtomicBoolean(true)
            stubs.onCall = {
                if (first.getAndSet(false)) {
                    clock.advance(provisioner.rowLease.plusSeconds(1))
                    takeover.set(provision(key))
                }
            }

            assertThat(provisioner.resumeDue()).isEqualTo(1)

            assertThat(takeover.get().statusCode()).isEqualTo(200)
            val row = status(key)
            assertThat(row["status"].asString()).isEqualTo("READY")
            assertThat(row["attempts"].asInt()).isEqualTo(1)
            // The worker's late answer was not recorded, and it did not go on to the profile step.
            assertThat(stubs.userCalls.get()).isEqualTo(1)
            assertThat(output.all).contains("lease lost before the outcome was recorded")
        }

        @Test
        fun `the row lease covers database waits and clock skew`() {
            // db-wait × 2 + token timeout (1 s in this test) × 2 + provisioning timeout + clock skew + margin
            assertThat(provisioner.rowLease).isEqualTo(Duration.ofSeconds(30 * 2 + 1 * 2 + 5 + 5 + 10))
        }

        @Test
        fun `two resume workers never process the same row twice`() {
            val keys = (1..6).map { "amc-u1:${ids.next()}" }
            keys.forEach {
                stubs.authFailures += 503
                assertProblem(provision(it), 503, "AI_PROVISIONING_INCOMPLETE")
            }
            clock.advance(Duration.ofSeconds(11))
            // Each remote call takes 5 s of application time. The second worker starts polling once the first is
            // busy: a lease taken for the whole batch would run out under it, a per-row lease cannot.
            val firstBusy = CountDownLatch(1)
            stubs.onCall = {
                synchronized(clock) { clock.advance(Duration.ofSeconds(5)) }
                firstBusy.countDown()
            }
            stubs.delayMillis = 20
            val start = CountDownLatch(1)

            val leased =
                Executors.newFixedThreadPool(2).use { executor ->
                    val workers =
                        listOf(start, firstBusy).map { ready ->
                            executor.submit(
                                Callable {
                                    ready.await()
                                    var total = 0
                                    val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
                                    while (keys.any { key -> status(key)["status"].asString() != "READY" } &&
                                        System.nanoTime() < deadline
                                    ) {
                                        total += provisioner.resumeDue()
                                    }
                                    total
                                },
                            )
                        }
                    start.countDown()
                    workers.map { it.get() }
                }

            keys.forEach { assertThat(status(it)["status"].asString()).isEqualTo("READY") }
            assertThat(leased.sum()).isEqualTo(keys.size)
            keys.forEach { assertThat(stubs.authCallsByKey.getValue(it).get()).isEqualTo(2) }
            assertThat(stubs.userCallsById).hasSize(keys.size)
            assertThat(stubs.userCallsById.values.map { it.get() }).containsOnly(1)
            assertThat(provisioner.rowLease).isGreaterThan(Duration.ofSeconds(20))
        }

        @Test
        fun `a token response that stalls mid-body fails only its row and the worker moves on`(output: CapturedOutput) {
            // An account-step row (auth-service token) is due before a profile-step row (user-service token).
            val accountKey = "amc-u1:${ids.next()}"
            val profileKey = "amc-u1:${ids.next()}"
            val accountId = ids.next()
            insertPending(accountKey, "ACCOUNT_PENDING", null, clock.instant().minusSeconds(2))
            insertPending(profileKey, "PROFILE_PENDING", accountId, clock.instant().minusSeconds(1))
            endpoint.stallResponses.set(1)

            assertThat(provisioner.resumeDue()).isEqualTo(2)

            val stalled = status(accountKey)
            assertThat(stalled["status"].asString()).isEqualTo("ACCOUNT_PENDING")
            assertThat(stalled["lastErrorCode"].asString()).isEqualTo("SERVICE_TOKEN_UNAVAILABLE")
            assertThat(stubs.authCalls.get()).isZero()
            assertThat(status(profileKey)["status"].asString()).isEqualTo("READY")
            assertThat(stubs.profiles).containsKey(accountId)
            assertThat(output.all).contains("TOKEN_ENDPOINT_TIMEOUT")
        }

        @Test
        fun `a token response that stalls answers the admin API with 503 and is retried after the backoff`() {
            val key = "amc-u1:${ids.next()}"
            endpoint.stallResponses.set(1)

            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            assertThat(status(key)["lastErrorCode"].asString()).isEqualTo("SERVICE_TOKEN_UNAVAILABLE")

            clock.advance(Duration.ofSeconds(11))
            assertThat(json(provision(key))["status"].asString()).isEqualTo("READY")
        }

        @Test
        fun `a profile 404 is retried, not taken as a refusal`() {
            val key = "amc-u1:${ids.next()}"
            stubs.userFailures += 404

            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            assertThat(status(key)["lastErrorCode"].asString()).isEqualTo("USER_STATUS_404")

            clock.advance(Duration.ofSeconds(11))
            assertThat(provisioner.resumeDue()).isEqualTo(1)
            assertThat(status(key)["status"].asString()).isEqualTo("READY")
        }

        @Test
        fun `a profile refusal after the account exists is reported for manual cleanup`(output: CapturedOutput) {
            val key = "amc-u1:${ids.next()}"
            stubs.userFailures += 400

            assertProblem(provision(key), 409, "AI_PROVISIONING_REJECTED")

            val failed = status(key)
            assertThat(failed["status"].asString()).isEqualTo("FAILED")
            assertThat(failed["failedStep"].asString()).isEqualTo("PROFILE")
            assertThat(failed["lastErrorCode"].asString()).isEqualTo("INTERNAL_ERROR")
            val accountId = stubs.accounts.getValue(key).toString()
            assertThat(failed["userId"].asString()).isEqualTo(accountId)
            assertThat(output.all).contains("account has no profile").contains(key).contains(accountId)
        }

        @Test
        fun `an account refusal fails at the account step`() {
            val key = "amc-u1:${ids.next()}"
            stubs.authFailures += 422

            assertProblem(provision(key), 409, "AI_PROVISIONING_REJECTED")

            val failed = status(key)
            assertThat(failed["failedStep"].asString()).isEqualTo("ACCOUNT")
            assertThat(failed["userId"].isNull).isTrue()
        }

        @Test
        fun `a single 403 is retried with the same token and the token is replaced only before the last attempt`() {
            val key = "amc-u1:${ids.next()}"
            stubs.userFailures += 403

            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            val issued = endpoint.requests.get()
            // The first 403 kept the user-service token: another key is provisioned without a new token request.
            assertThat(json(provision("amc-u1:${ids.next()}"))["status"].asString()).isEqualTo("READY")
            assertThat(endpoint.requests.get()).isEqualTo(issued)
            stubs.userFailures += 403

            // The second 403 (one attempt before suspension) drops it, so the next attempt carries a new token.
            clock.advance(Duration.ofSeconds(11))
            assertThat(provisioner.resumeDue()).isEqualTo(1)
            assertThat(status(key)["lastErrorCode"].asString()).isEqualTo("USER_STATUS_403")
            assertThat(endpoint.requests.get()).isEqualTo(issued)
            clock.advance(Duration.ofSeconds(21))
            assertThat(provisioner.resumeDue()).isEqualTo(1)

            val done = status(key)
            assertThat(done["status"].asString()).isEqualTo("READY")
            assertThat(done["suspended"].asBoolean()).isFalse()
            assertThat(endpoint.requests.get()).isEqualTo(issued + 1)
        }

        @Test
        fun `account answers that fail validation are retried, never recorded`() {
            val key = "amc-u1:${ids.next()}"
            val valid = """"accountId":"${ids.next()}","accountType":"AI_AGENT","status":"ACTIVE""""
            val invalid =
                listOf(
                    """{$valid,"provisioningKey":"amc-u1:another"}""",
                    """{"accountId":"${ids.next()}","accountType":"HUMAN","status":"ACTIVE","provisioningKey":"$key"}""",
                    """{"accountId":"${ids.next()}","accountType":"AI_AGENT","status":"SUSPENDED","provisioningKey":"$key"}""",
                    """{"accountId":"${UUID.randomUUID()}","accountType":"AI_AGENT","status":"ACTIVE","provisioningKey":"$key"}""",
                    """{"accountType":"AI_AGENT","status":"ACTIVE","provisioningKey":"$key"}""",
                    """["not", "an", "object"]""",
                    "not json",
                    """{"pad":"${"x".repeat(70 * 1024)}"}""",
                )

            invalid.forEachIndexed { index, body ->
                stubs.authBodies += body
                assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
                val row = status(key)
                assertThat(row["status"].asString()).isEqualTo("ACCOUNT_PENDING")
                assertThat(row["lastErrorCode"].asString()).isEqualTo("AUTH_RESPONSE_INVALID")
                assertThat(row["userId"].isNull).isTrue()
                assertThat(row["attempts"].asInt()).isEqualTo(index + 1)
            }
            assertThat(stubs.userCalls.get()).isZero()

            val ready = json(provision(key))
            assertThat(ready["status"].asString()).isEqualTo("READY")
            assertThat(UUID.fromString(ready["userId"].asString())).isEqualTo(stubs.accounts[key])
        }

        @Test
        fun `profile answers that fail validation are retried and keep the profile pending`() {
            val key = "amc-u1:${ids.next()}"
            stubs.userFailures += 500
            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            val userId = status(key)["userId"].asString()
            val invalid =
                listOf(
                    """{"userId":"${ids.next()}","actorKind":"AI","ready":true,"approvedConfigVersion":1}""",
                    """{"userId":"$userId","actorKind":"HUMAN","ready":true,"approvedConfigVersion":1}""",
                    """{"userId":"$userId","actorKind":"AI","ready":false,"approvedConfigVersion":1}""",
                    """{"userId":"$userId","actorKind":"AI","ready":true,"approvedConfigVersion":2}""",
                    "",
                    """{"pad":"${"x".repeat(70 * 1024)}"}""",
                )

            invalid.forEach { body ->
                stubs.userBodies += body
                assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
                val row = status(key)
                assertThat(row["status"].asString()).isEqualTo("PROFILE_PENDING")
                assertThat(row["lastErrorCode"].asString()).isEqualTo("USER_RESPONSE_INVALID")
            }
            assertProblem(register(UUID.fromString(userId)), 409, "AI_USER_NOT_PROVISIONED")

            assertThat(json(provision(key))["status"].asString()).isEqualTo("READY")
            assertThat(stubs.authCalls.get()).isEqualTo(1)
        }

        @Test
        fun `repeated 403 suspends automatic retries until the request is repeated`(output: CapturedOutput) {
            val key = "amc-u1:${ids.next()}"
            repeat(4) { stubs.userFailures += 403 }

            assertProblem(provision(key), 503, "AI_PROVISIONING_INCOMPLETE")
            // Second and third 403 from the resume worker (each after the token reissue interval).
            repeat(2) {
                clock.advance(Duration.ofSeconds(61))
                assertThat(provisioner.resumeDue()).isEqualTo(1)
            }
            val suspended = status(key)
            assertThat(suspended["status"].asString()).isEqualTo("PROFILE_PENDING")
            assertThat(suspended["suspended"].asBoolean()).isTrue()
            assertThat(suspended["lastErrorCode"].asString()).isEqualTo("USER_STATUS_403")
            assertThat(output.all).contains("suspended after repeated 403")

            // The worker leaves it alone however long it waits.
            clock.advance(Duration.ofHours(1))
            assertThat(provisioner.resumeDue()).isZero()
            assertThat(stubs.userCalls.get()).isEqualTo(3)

            // An operator repeats the request: still 403 → reported as suspended; fixed → completes.
            assertProblem(provision(key), 503, "AI_PROVISIONING_SUSPENDED")
            clock.advance(Duration.ofSeconds(31))
            val resumed = json(provision(key))
            assertThat(resumed["status"].asString()).isEqualTo("READY")
            assertThat(resumed["suspended"].asBoolean()).isFalse()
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
            assertThat(failed["failedStep"].asString()).isEqualTo("PROFILE")
            assertThat(failed["userId"].asString()).isEqualTo(stubs.accounts.getValue(human).toString())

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
            // The rejected token was issued moments ago: no new token before the reissue interval.
            assertThat(gatewayClient.infer(call)).isEqualTo(InferenceResult.Failed(0, "SERVICE_TOKEN_UNAVAILABLE"))
            assertThat(endpoint.requests.get()).isEqualTo(issued)
            clock.advance(Duration.ofSeconds(30))
            val later = call.copy(deadline = clock.instant().plusSeconds(30))
            assertThat(gatewayClient.infer(later)).isInstanceOf(InferenceResult.Completed::class.java)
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

        private fun insertPending(
            key: String,
            status: String,
            accountId: UUID?,
            due: Instant,
        ) {
            AgentTestProperties
                .migratorJdbc()
                .sql(
                    """
                    INSERT INTO ai_user_provisioning (provisioning_key, approved_config_version, nickname, bio, status,
                        account_id, next_attempt_at, created_at, updated_at)
                    VALUES (:key, 1, 'helper_ai', 'Answers questions', :status, :account, :due, :due, :due)
                    """.trimIndent(),
                ).param("key", key)
                .param("status", status)
                .param("account", accountId)
                .param("due", due.atOffset(java.time.ZoneOffset.UTC))
                .update()
        }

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
                // Short enough that a stalled token response fails fast in tests.
                registry.add("ai.agent.service-client.timeout") { "1s" }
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
