package com.github.teamjegl.ai.gateway

import com.github.teamjegl.ai.gateway.audit.InferenceAudit
import com.github.teamjegl.ai.gateway.inference.InferenceRequest
import com.github.teamjegl.ai.gateway.inference.InferenceService
import com.github.teamjegl.ai.gateway.inference.Maintenance
import com.github.teamjegl.ai.gateway.inference.RequestMeta
import com.github.teamjegl.ai.gateway.provider.ProviderOutcome
import com.github.teamjegl.ai.gateway.task.TaskContext
import com.github.teamjegl.ai.gateway.task.TaskDecision
import com.github.teamjegl.ai.shared.Caller
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestDatabase
import com.github.teamjegl.ai.shared.TestIssuer
import com.github.teamjegl.ai.shared.TokenKind
import com.github.teamjegl.common.core.UuidV7Generator
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(GatewayTestBeans::class)
@Suppress("LargeClass", "TooManyFunctions")
class InferenceApiTest
    @Autowired
    constructor(
        private val tasks: TestTasks,
        private val provider: ScriptedProvider,
        private val clock: TestClock,
        private val db: JdbcClient,
        private val mapper: ObjectMapper,
        private val audit: InferenceAudit,
        private val maintenance: Maintenance,
        private val executor: ControllableExecutor,
        private val inferenceService: InferenceService,
        @LocalServerPort private val port: Int,
    ) {
        private val accounts = GatewayTestProperties.accounts
        private val ownerDb =
            JdbcClient.create(DriverManagerDataSource(accounts.url, accounts.migratorUser, accounts.migratorPassword))
        private val ids = UuidV7Generator()
        private val http = HttpClient.newHttpClient()
        private val serviceToken = TestIssuer.service("ai-agent-service", "ai.inference:invoke", "ai-gateway")

        @BeforeEach
        fun reset() {
            provider.reset()
            executor.reset()
            clock.now = Instant.parse("2026-12-14T00:00:10Z")
        }

        @Test
        fun `mock inference is deterministic, matches the contract and records usage and audit`() {
            val agent = ids.next()
            val first = task(agent)
            val second = task(agent)

            val a = call(body(first, input = "Select a candidate action."))
            val b = call(body(second, input = "A different input"))

            assertThat(a.statusCode()).isEqualTo(200)
            assertThat(a.headers().firstValue("Content-Type").get()).startsWith("application/json")
            assertThat(schemaErrors("AiInferenceResponse", a.body())).isEmpty()
            val left = json(a)
            val right = json(b)
            assertThat(left["output"].asString()).isEqualTo("Mock inference completed.")
            assertThat(left["usage"]).isEqualTo(right["usage"])
            assertThat(left["cost"]["amountMinor"].asInt()).isZero()
            assertThat(left["inferenceId"]).isNotEqualTo(right["inferenceId"])
            assertThat(left.propertyNames().toList()).isEqualTo(right.propertyNames().toList())

            val usage =
                db
                    .sql(
                        """
                        SELECT input_tokens, output_tokens, cached_input_tokens, reasoning_tokens, cost_state,
                               cost_amount_minor, cost_currency, provider FROM inference_attempt WHERE inference_id = :id
                        """.trimIndent(),
                    ).param("id", UUID.fromString(left["inferenceId"].asString()))
                    .query()
                    .singleRow()
            assertThat(usage)
                .containsEntry("input_tokens", 5)
                .containsEntry("output_tokens", 4)
                .containsEntry("cached_input_tokens", 0)
                .containsEntry("reasoning_tokens", 0)
                .containsEntry("cost_state", "NONE")
                .containsEntry("cost_amount_minor", 0L)
                .containsEntry("cost_currency", null)
                .containsEntry("provider", "mock")
            val audits = auditRows(first)
            assertThat(audits).hasSize(1)
            assertThat(audits[0])
                .containsEntry("outcome", "SUCCEEDED")
                .containsEntry("caller_client_id", "ai-agent-service")
                .containsEntry("agent_id", agent)
                .containsEntry("input_tokens", 5)
            assertThat(audits[0].values.map { it.toString() }).noneMatch { it.contains("candidate action") }
        }

        @Test
        fun `same key and body replays the first response without running or consuming quota`() {
            val task = task(ids.next())
            val key = ids.next()
            val first = call(body(task), key)
            repeat(4) {
                val replay = call(body(task), key)
                assertThat(replay.statusCode()).isEqualTo(200)
                assertThat(replay.body()).isEqualTo(first.body())
            }
            assertThat(provider.calls.get()).isEqualTo(1)
            assertThat(attempts(task)).isEqualTo(1)
            assertThat(auditRows(task).map { it["outcome"] }).containsExactly(
                "SUCCEEDED",
                "REPLAYED",
                "REPLAYED",
                "REPLAYED",
                "REPLAYED",
            )
        }

        @Test
        fun `same key with a different body is rejected with 422`() {
            val task = task(ids.next())
            val key = ids.next()
            call(body(task), key)
            val changed = call(body(task, input = "changed"), key)
            assertProblem(changed, 422, "IDEMPOTENCY_KEY_MISMATCH")
            // Formatting and key order do not count as a change.
            val reordered =
                """{"input":"Select a candidate action.","modelId":"mock:fixture-v1",""" +
                    """ "featureKey" : "ai-agent.action","taskId":"$task"}"""
            assertThat(call(reordered, key).statusCode()).isEqualTo(200)
        }

        @Test
        fun `a request for a key still running gets 409 in progress and the agent slot gets 429`() {
            val agent = ids.next()
            val task = task(agent)
            val key = ids.next()
            val gate = CountDownLatch(1)
            provider.gate.set(gate)
            provider.started = CountDownLatch(1)
            val running = CompletableFuture.supplyAsync { call(body(task), key) }
            assertThat(provider.started!!.await(5, TimeUnit.SECONDS)).isTrue()

            assertProblem(call(body(task), key), 409, "IDEMPOTENCY_REQUEST_IN_PROGRESS")
            val busy = call(body(task(agent)))
            assertProblem(busy, 429, "RATE_LIMITED")
            assertThat(busy.headers().firstValue("Retry-After")).isPresent()
            // Another agent is not blocked by this agent's slot.
            assertThat(call(body(task(ids.next()))).statusCode()).isEqualTo(200)

            gate.countDown()
            assertThat(running.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200)
            assertThat(call(body(task(agent))).statusCode()).isEqualTo(200)
        }

        @Test
        fun `per-agent calls per minute come from settings and reset in the next window`() {
            val agent = ids.next()
            repeat(3) { assertThat(call(body(task(agent))).statusCode()).isEqualTo(200) }
            val limited = call(body(task(agent)))
            assertProblem(limited, 429, "RATE_LIMITED")
            assertThat(limited.headers().firstValue("Retry-After").get()).isEqualTo("50")
            val rejectedTask = task(agent)
            assertProblem(call(body(rejectedTask)), 429, "RATE_LIMITED")
            assertThat(auditRows(rejectedTask).map { it["outcome"] }).containsExactly("QUOTA_REJECTED")

            clock.advance(Duration.ofMinutes(1))
            assertThat(call(body(task(agent))).statusCode()).isEqualTo(200)
        }

        @Test
        fun `provider failure before the model ran is not stored and the same key can run again`() {
            val task = task(ids.next())
            val key = ids.next()
            provider.failure = ProviderOutcome.Unavailable(invoked = false)
            val failed = call(body(task), key)
            assertProblem(failed, 503, "DEPENDENCY_UNAVAILABLE")
            assertThat(failed.headers().firstValue("Retry-After").get()).isEqualTo("1")

            provider.failure = null
            assertThat(call(body(task), key).statusCode()).isEqualTo(200)
        }

        @Test
        fun `provider failure after the model ran is final and replayed`() {
            val task = task(ids.next())
            val key = ids.next()
            provider.failure = ProviderOutcome.Unavailable(invoked = true)
            val failed = call(body(task), key)
            assertProblem(failed, 503, "DEPENDENCY_UNAVAILABLE")

            provider.failure = null
            val replay = call(body(task), key)
            assertThat(replay.statusCode()).isEqualTo(503)
            assertThat(replay.body()).isEqualTo(failed.body())
            assertThat(provider.calls.get()).isEqualTo(1)
            assertThat(attempts(task)).isEqualTo(1)
        }

        @Test
        fun `deadline during the provider call cancels it and stores 504`() {
            val task = ids.next()
            tasks.allow(task, ids.next(), deadline = Duration.ofMillis(150))
            provider.delay = Duration.ofMillis(450)
            val key = ids.next()
            val timedOut = call(body(task), key)
            assertProblem(timedOut, 504, "AI_INFERENCE_TIMEOUT")
            assertThat(json(timedOut)["type"].asString()).isEqualTo("urn:team-jegl:problem:ai-inference-timeout")
            assertThat(json(timedOut)["title"].asString()).isEqualTo("Inference timed out")
            awaitInterrupted()

            provider.delay = Duration.ZERO
            val replay = call(body(task), key)
            assertThat(replay.body()).isEqualTo(timedOut.body())
            assertThat(auditRows(task).map { it["outcome"] }).containsExactly("TIMED_OUT", "REPLAYED")
        }

        @Test
        fun `deadline before the provider call returns 504 without storing`() {
            val task = ids.next()
            val agent = ids.next()
            tasks.allow(task, agent, deadline = Duration.ofMillis(-1))
            val key = ids.next()
            assertProblem(call(body(task), key), 504, "AI_INFERENCE_TIMEOUT")
            assertThat(provider.calls.get()).isZero()

            tasks.allow(task, agent)
            assertThat(call(body(task), key).statusCode()).isEqualTo(200)
        }

        @Test
        fun `execution policy denial and outage block the call`() {
            val denied = ids.next()
            assertProblem(call(body(denied)), 403, "AUTH_FORBIDDEN")
            assertThat(auditRows(denied).single()).containsEntry("outcome", "POLICY_REJECTED")

            val unavailable = ids.next()
            tasks.decisions[unavailable] = { TaskDecision.Unavailable }
            val key = ids.next()
            assertProblem(call(body(unavailable), key), 503, "DEPENDENCY_UNAVAILABLE")
            tasks.allow(unavailable, ids.next())
            assertThat(call(body(unavailable), key).statusCode()).isEqualTo(200)
            assertThat(provider.calls.get()).isEqualTo(1)
        }

        @Test
        fun `validation failures report pointers without echoing input`() {
            val task = task(ids.next())
            val noKey = send(body(task), null)
            assertProblem(noKey, 400, "VALIDATION_FAILED")
            assertThat(json(noKey)["errors"][0]["pointer"].asString()).isEqualTo("#/header/Idempotency-Key")
            assertThat(json(send(body(task), "not-a-uuid"))["errors"][0]["code"].asString()).isEqualTo("INVALID_FORMAT")

            val badModel = call(body(task).replace("mock:fixture-v1", "paid:model"))
            assertProblem(badModel, 400, "VALIDATION_FAILED")
            assertThat(schemaErrors("Problem", badModel.body())).isEmpty()
            assertThat(json(badModel)["errors"][0]["pointer"].asString()).isEqualTo("/modelId")
            assertThat(json(badModel)["errors"][0]["code"].asString()).isEqualTo("UNSUPPORTED_VALUE")

            val secret = "x".repeat(4097)
            val tooLong = call(body(task, input = secret))
            assertThat(errors(tooLong)).containsExactly("/input:TOO_LONG")
            assertThat(tooLong.body()).doesNotContain("xxxx")
            assertThat(call(body(task, input = "가".repeat(4096))).statusCode()).isEqualTo(200)

            val wrong =
                call("""{"taskId":"nope","featureKey":"Bad Key","modelId":1,"input":"","extra":true}""")
            assertThat(errors(wrong)).containsExactlyInAnyOrder(
                "/extra:UNKNOWN_FIELD",
                "/taskId:INVALID_FORMAT",
                "/featureKey:INVALID_FORMAT",
                "/modelId:INVALID_TYPE",
                "/input:TOO_SHORT",
            )
            assertThat(errors(call("{}"))).hasSize(4)
            assertThat(errors(call("[]"))).containsExactly(":INVALID_TYPE")
            assertProblem(call("{"), 400, "VALIDATION_FAILED")
            assertThat(provider.calls.get()).isEqualTo(1)
        }

        @Test
        fun `only service tokens with the inference scope and gateway audience are accepted`() {
            val task = task(ids.next())
            val anonymous = send(body(task), ids.next().toString(), token = null)
            assertProblem(anonymous, 401, "AUTH_UNAUTHENTICATED")
            assertThat(anonymous.headers().firstValue("WWW-Authenticate").get()).isEqualTo("Bearer")
            val otherAudience = TestIssuer.service("ai-agent-service", "ai.inference:invoke", "social-service")
            assertProblem(send(body(task), ids.next().toString(), otherAudience), 401, "AUTH_UNAUTHENTICATED")
            val noScope = TestIssuer.service("ai-agent-service", "other", "ai-gateway")
            val insufficient = send(body(task), ids.next().toString(), noScope)
            assertProblem(insufficient, 403, "AUTH_INSUFFICIENT_SCOPE")
            assertThat(insufficient.headers().firstValue("WWW-Authenticate").get()).contains("ai.inference:invoke")
            val user = TestIssuer.user(ids.next(), "ai.inference:invoke", "ai-gateway", roles = listOf("ADMIN"))
            assertProblem(send(body(task), ids.next().toString(), user), 403, "AUTH_FORBIDDEN")
            val expired =
                TestIssuer.service(
                    "ai-agent-service",
                    "ai.inference:invoke",
                    "ai-gateway",
                    mapOf("iat" to Instant.now().epochSecond - 2000, "exp" to Instant.now().epochSecond + 600),
                )
            assertProblem(send(body(task), ids.next().toString(), expired), 401, "AUTH_UNAUTHENTICATED")
            assertProblem(get("/api/v1/other"), 403, "AUTH_FORBIDDEN")
            assertThat(provider.calls.get()).isZero()

            val rejected =
                db
                    .sql("SELECT caller_client_id, reason_code FROM inference_audit WHERE outcome = 'AUTH_REJECTED'")
                    .query()
                    .listOfRows()
            assertThat(rejected.map { it["reason_code"] }).contains("AUTH_UNAUTHENTICATED", "AUTH_INSUFFICIENT_SCOPE")
        }

        @Test
        fun `audit table enforces role separation, 90-day delete boundary and blocks truncate`() {
            assertThat(db.sql("SELECT current_user").query(String::class.java).single()).isEqualTo(accounts.appUser)
            val dbNow =
                db
                    .sql("SELECT CURRENT_TIMESTAMP")
                    .query(OffsetDateTime::class.java)
                    .single()
                    .toInstant()
            val recentTask = task(ids.next())
            clock.now = dbNow.minus(Duration.ofDays(89))
            assertThat(call(body(recentTask)).statusCode()).isEqualTo(200)
            val recentId = auditRows(recentTask).single()["id"] as UUID

            val expiredTask = task(ids.next())
            clock.now = dbNow.minus(Duration.ofDays(91))
            assertThat(call(body(expiredTask)).statusCode()).isEqualTo(200)
            val expiredId = auditRows(expiredTask).single()["id"] as UUID
            clock.now = dbNow

            assertUnconfiguredPurgeFailsClosed(expiredTask)
            assertAppRoleAuditPermissions(dbNow, expiredId)
            assertOwnerRoleAuditPermissions(expiredId)
            assertPurgerRoleAuditPermissions(dbNow, recentId, expiredId, recentTask, expiredTask)
        }

        @Test
        fun `kill switch engaged before provider invocation blocks call, releases key and refunds quota`() {
            val agent = ids.next()
            val blocked = ids.next()
            val key = ids.next()
            tasks.sequence(
                blocked,
                { now -> permitContext(blocked, agent, now) },
                { TaskDecision.Denied("TASK_NOT_PERMITTED") },
            )

            assertProblem(call(body(blocked), key), 403, "AUTH_FORBIDDEN")
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(key)).isNull()
            assertThat(auditRows(blocked).single())
                .containsEntry("outcome", "POLICY_REJECTED")
                .containsEntry("reason_code", "TASK_NOT_PERMITTED")
            // Quota was refunded, so the full per-agent-per-minute allowance (3) remains available.
            repeat(3) { assertThat(call(body(task(agent))).statusCode()).isEqualTo(200) }
        }

        @Test
        fun `activity period expiry and permit expiry before provider invocation block execution`() {
            val agent = ids.next()
            val endedTask = ids.next()
            val endedKey = ids.next()
            tasks.sequence(
                endedTask,
                { now -> permitContext(endedTask, agent, now) },
                { now -> permitContext(endedTask, agent, now, activeUntil = now) },
            )
            assertProblem(call(body(endedTask), endedKey), 403, "AUTH_FORBIDDEN")
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(endedKey)).isNull()
            assertThat(auditRows(endedTask).single())
                .containsEntry("outcome", "POLICY_REJECTED")
                .containsEntry("reason_code", "ACTIVITY_PERIOD_ENDED")

            val expiredPermitTask = ids.next()
            val expiredPermitKey = ids.next()
            tasks.sequence(
                expiredPermitTask,
                { now -> permitContext(expiredPermitTask, agent, now) },
                { now -> permitContext(expiredPermitTask, agent, now, permitExpiresAt = now) },
            )
            assertProblem(call(body(expiredPermitTask), expiredPermitKey), 403, "AUTH_FORBIDDEN")
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(expiredPermitKey)).isNull()
            assertThat(auditRows(expiredPermitTask).single())
                .containsEntry("outcome", "POLICY_REJECTED")
                .containsEntry("reason_code", "PERMIT_EXPIRED")
        }

        @Test
        fun `agent version or kill switch generation change before provider invocation blocks execution`() {
            val agent = ids.next()
            listOf(
                { id: UUID, now: Instant -> permitContext(id, agent, now, agentVersion = 2L) },
                { id: UUID, now: Instant -> permitContext(id, agent, now, agentKillSwitchGeneration = 1L) },
                { id: UUID, now: Instant -> permitContext(id, agent, now, globalKillSwitchGeneration = 1L) },
                { id: UUID, now: Instant -> permitContext(id, ids.next(), now) },
            ).forEach { mutated ->
                val taskId = ids.next()
                val key = ids.next()
                tasks.sequence(
                    taskId,
                    { now -> permitContext(taskId, agent, now) },
                    { now -> mutated(taskId, now) },
                )
                assertProblem(call(body(taskId), key), 403, "AUTH_FORBIDDEN")
                assertThat(idempotencyRow(key)).isNull()
                assertThat(auditRows(taskId).single())
                    .containsEntry("outcome", "POLICY_REJECTED")
                    .containsEntry("reason_code", "POLICY_CHANGED_BEFORE_EXECUTION")
            }
            assertThat(provider.calls.get()).isZero()
        }

        @Test
        fun `policy outage right before provider returns 503, releases key and retry succeeds`() {
            val agent = ids.next()
            val taskId = ids.next()
            val key = ids.next()
            tasks.sequence(
                taskId,
                { now -> permitContext(taskId, agent, now) },
                { TaskDecision.Unavailable },
            )

            val failed = call(body(taskId), key)
            assertProblem(failed, 503, "DEPENDENCY_UNAVAILABLE")
            assertThat(failed.headers().firstValue("Retry-After").get()).isEqualTo("1")
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(key)).isNull()
            assertThat(auditRows(taskId).single())
                .containsEntry("outcome", "DEPENDENCY_UNAVAILABLE")
                .containsEntry("reason_code", "EXECUTION_POLICY_UNAVAILABLE")

            tasks.allow(taskId, agent)
            assertThat(call(body(taskId), key).statusCode()).isEqualTo(200)
            assertThat(provider.calls.get()).isEqualTo(1)
        }

        @Test
        fun `activeUntil caps the provider execution deadline`() {
            val agent = ids.next()
            val taskId = ids.next()
            tasks.decisions[taskId] = { now ->
                permitContext(
                    taskId,
                    agent,
                    now,
                    deadline = now.plusSeconds(60),
                    activeUntil = now.plusMillis(150),
                )
            }
            provider.delay = Duration.ofMillis(450)
            val timedOut = call(body(taskId))
            assertProblem(timedOut, 504, "AI_INFERENCE_TIMEOUT")
            awaitInterrupted()
        }

        @Test
        fun `queued executor timeout before provider starts does not store 504 and retry succeeds`() {
            val agent = ids.next()
            val taskId = ids.next()
            val key = ids.next()
            tasks.allow(taskId, agent, deadline = Duration.ofMillis(100))
            val hold = CountDownLatch(1)
            executor.holdBeforeRun.set(hold)

            try {
                val timedOut = call(body(taskId), key)
                assertProblem(timedOut, 504, "AI_INFERENCE_TIMEOUT")
                assertThat(provider.calls.get()).isZero()
                assertThat(idempotencyRow(key)).isNull()
                assertThat(auditRows(taskId).single())
                    .containsEntry("outcome", "TIMED_OUT")
                    .containsEntry("reason_code", "TIMEOUT_BEFORE_PROVIDER_START")
            } finally {
                executor.holdBeforeRun.set(null)
                hold.countDown()
            }
            assertThat(provider.calls.get()).isZero()

            tasks.allow(taskId, agent)
            assertThat(call(body(taskId), key).statusCode()).isEqualTo(200)
            assertThat(provider.calls.get()).isEqualTo(1)
        }

        @Test
        fun `executor rejection before provider starts returns 503 without storing and retry succeeds`() {
            val agent = ids.next()
            val taskId = task(agent)
            val key = ids.next()
            executor.rejectNext = true

            val rejected = call(body(taskId), key)
            assertProblem(rejected, 503, "DEPENDENCY_UNAVAILABLE")
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(key)).isNull()
            assertThat(auditRows(taskId).single())
                .containsEntry("outcome", "PROVIDER_UNAVAILABLE")
                .containsEntry("reason_code", "PROVIDER_NOT_INVOKED")

            assertThat(call(body(taskId), key).statusCode()).isEqualTo(200)
            assertThat(provider.calls.get()).isEqualTo(1)
        }

        @Test
        fun `metering and audit failures roll back idempotency completion on success and failure`() {
            assertPersistenceRollback(failTable = "inference_attempt", providerFailure = null)
            assertPersistenceRollback(failTable = "inference_audit", providerFailure = null)
            assertPersistenceRollback(failTable = "inference_attempt", providerFailure = ProviderOutcome.Unavailable(invoked = true))
            assertPersistenceRollback(failTable = "inference_audit", providerFailure = ProviderOutcome.Unavailable(invoked = true))
        }

        @Test
        fun `queued worker rejects call when permit expires while waiting in queue`() {
            val agent = ids.next()
            val taskId = task(agent)
            val key = ids.next()
            val hold = CountDownLatch(1)
            val submitted = CountDownLatch(1)
            executor.holdBeforeRun.set(hold)
            executor.submitted.set(submitted)

            val responseFuture = CompletableFuture.supplyAsync { call(body(taskId), key) }
            try {
                assertThat(submitted.await(5, TimeUnit.SECONDS)).isTrue()
                clock.advance(Duration.ofSeconds(3))
            } finally {
                executor.holdBeforeRun.set(null)
                executor.submitted.set(null)
                hold.countDown()
            }

            val rejected = responseFuture.get(5, TimeUnit.SECONDS)
            assertProblem(rejected, 403, "AUTH_FORBIDDEN")
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(key)).isNull()
            assertThat(auditRows(taskId).single())
                .containsEntry("outcome", "POLICY_REJECTED")
                .containsEntry("reason_code", "PERMIT_EXPIRED")
            repeat(3) { assertThat(call(body(task(agent))).statusCode()).isEqualTo(200) }
        }

        @Test
        fun `queued worker rejects call when kill switch generation bumps while waiting in queue`() {
            val agent = ids.next()
            val taskId = ids.next()
            val key = ids.next()
            tasks.decisions[taskId] = { now -> permitContext(taskId, agent, now) }
            val hold = CountDownLatch(1)
            val submitted = CountDownLatch(1)
            executor.holdBeforeRun.set(hold)
            executor.submitted.set(submitted)

            val responseFuture = CompletableFuture.supplyAsync { call(body(taskId), key) }
            try {
                assertThat(submitted.await(5, TimeUnit.SECONDS)).isTrue()
                tasks.decisions[taskId] = { now -> permitContext(taskId, agent, now, globalKillSwitchGeneration = 1L) }
            } finally {
                executor.holdBeforeRun.set(null)
                executor.submitted.set(null)
                hold.countDown()
            }

            val rejected = responseFuture.get(5, TimeUnit.SECONDS)
            assertProblem(rejected, 403, "AUTH_FORBIDDEN")
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(key)).isNull()
            assertThat(auditRows(taskId).single())
                .containsEntry("outcome", "POLICY_REJECTED")
                .containsEntry("reason_code", "POLICY_CHANGED_BEFORE_EXECUTION")
            repeat(3) { assertThat(call(body(task(agent))).statusCode()).isEqualTo(200) }
        }

        @Test
        fun `oversized permit ttl fails closed without invoking provider`() {
            val agent = ids.next()
            val taskId = ids.next()
            val key = ids.next()
            tasks.decisions[taskId] = { now -> permitContext(taskId, agent, now, permitExpiresAt = now.plusSeconds(10)) }

            assertProblem(call(body(taskId), key), 403, "AUTH_FORBIDDEN")
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(key)).isNull()
            assertThat(auditRows(taskId).single())
                .containsEntry("outcome", "POLICY_REJECTED")
                .containsEntry("reason_code", "PERMIT_TTL_EXCEEDED")
            repeat(3) { assertThat(call(body(task(agent))).statusCode()).isEqualTo(200) }
        }

        @Test
        fun `interrupted caller before provider starts releases key, refunds quota, allows retry and restores interrupt flag`() {
            val agent = ids.next()
            val taskId = task(agent)
            val key = ids.next()
            val hold = CountDownLatch(1)
            val submitted = CountDownLatch(1)
            executor.holdBeforeRun.set(hold)
            executor.submitted.set(submitted)

            val outcome =
                runInterruptedInference(
                    taskId = taskId,
                    key = key,
                    traceId = "trace-interrupt-before-start",
                    awaitParked = { assertThat(submitted.await(5, TimeUnit.SECONDS)).isTrue() },
                    release = {
                        executor.holdBeforeRun.set(null)
                        executor.submitted.set(null)
                        hold.countDown()
                    },
                )

            assertThat(outcome.thrown).isInstanceOf(ProblemException::class.java)
            val problem = outcome.thrown as ProblemException
            assertThat(problem.status).isEqualTo(503)
            assertThat(problem.code).isEqualTo("DEPENDENCY_UNAVAILABLE")
            assertThat(problem.retryAfterSeconds).isEqualTo(1L)
            assertThat(outcome.interruptedAfter).isTrue()
            assertThat(provider.calls.get()).isZero()
            assertThat(idempotencyRow(key)).isNull()
            assertThat(slotCount(agent)).isZero()
            assertThat(auditRows(taskId).single())
                .containsEntry("outcome", "PROVIDER_UNAVAILABLE")
                .containsEntry("reason_code", "INTERRUPTED_BEFORE_PROVIDER_START")
                .containsEntry("http_status", 503)

            assertThat(call(body(taskId), key).statusCode()).isEqualTo(200)
            assertThat(provider.calls.get()).isEqualTo(1)
            // Per-minute quota was refunded, so 2 additional calls (total 3) succeed in the same minute.
            repeat(2) { assertThat(call(body(task(agent))).statusCode()).isEqualTo(200) }
        }

        @Test
        fun `interrupted caller after provider starts keeps key in progress, releases slot and restores interrupt flag`() {
            val agent = ids.next()
            val taskId = task(agent)
            val key = ids.next()
            val gate = CountDownLatch(1)
            provider.gate.set(gate)
            provider.started = CountDownLatch(1)

            val outcome =
                runInterruptedInference(
                    taskId = taskId,
                    key = key,
                    traceId = "trace-interrupt-after-start",
                    awaitParked = { assertThat(provider.started!!.await(5, TimeUnit.SECONDS)).isTrue() },
                    release = { gate.countDown() },
                )

            assertThat(outcome.thrown).isInstanceOf(InterruptedException::class.java)
            assertThat(outcome.interruptedAfter).isTrue()
            assertThat(provider.calls.get()).isEqualTo(1)
            assertThat(slotCount(agent)).isZero()
            assertThat(idempotencyRow(key))
                .isNotNull()
                .containsEntry("state", "IN_PROGRESS")
            assertProblem(call(body(taskId), key), 409, "IDEMPOTENCY_REQUEST_IN_PROGRESS")
        }

        private data class InterruptOutcome(
            val thrown: Throwable?,
            val interruptedAfter: Boolean,
        )

        private fun runInterruptedInference(
            taskId: UUID,
            key: UUID,
            traceId: String,
            awaitParked: () -> Unit,
            release: () -> Unit,
        ): InterruptOutcome {
            val thrown = AtomicReference<Throwable?>()
            val interruptedAfter = AtomicBoolean(false)
            val finished = CountDownLatch(1)
            val callerThread =
                Thread {
                    try {
                        inferenceService.infer(
                            InferenceRequest(taskId, "ai-agent.action", "mock:fixture-v1", "Select a candidate action."),
                            RequestMeta(
                                Caller(TokenKind.SERVICE, "ai-agent-service", "ai-agent-service"),
                                key,
                                traceId,
                                "/api/v1/internal/ai/inferences",
                            ),
                        )
                    } catch (ex: ProblemException) {
                        thrown.set(ex)
                        interruptedAfter.set(Thread.currentThread().isInterrupted)
                    } catch (ex: InterruptedException) {
                        thrown.set(ex)
                        interruptedAfter.set(Thread.currentThread().isInterrupted)
                    } finally {
                        finished.countDown()
                    }
                }.apply {
                    uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> thrown.set(error) }
                }
            callerThread.start()
            try {
                awaitParked()
                awaitThreadState(callerThread, Thread.State.TIMED_WAITING)
                callerThread.interrupt()
                assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue()
            } finally {
                release()
            }
            return InterruptOutcome(thrown.get(), interruptedAfter.get())
        }

        @Test
        fun `idempotency keys expire after 24 hours`() {
            val agent = ids.next()
            val task = task(agent)
            val key = ids.next()
            val first = json(call(body(task), key))
            clock.advance(Duration.ofHours(25))
            maintenance.purge()
            val count =
                db
                    .sql("SELECT count(*) FROM inference_idempotency WHERE idempotency_key = :key")
                    .param("key", key)
                    .query(Int::class.java)
                    .single()
            assertThat(count).isZero()
            val again = json(call(body(task), key))
            assertThat(again["inferenceId"]).isNotEqualTo(first["inferenceId"])
        }

        private fun assertUnconfiguredPurgeFailsClosed(expiredTask: UUID) {
            val unconfigured =
                InferenceAudit(
                    db,
                    clock,
                    GatewayProperties(GatewayProperties.Security(issuer = "http://issuer.invalid")),
                    TestDatabase.url,
                )
            assertThat(unconfigured.purge()).isZero()
            assertThat(auditRows(expiredTask)).hasSize(1)
        }

        private fun assertAppRoleAuditPermissions(
            dbNow: Instant,
            expiredId: UUID,
        ) {
            val appJdbc = JdbcClient.create(DriverManagerDataSource(accounts.url, accounts.appUser, accounts.appPassword))
            val insertedId = ids.next()
            appJdbc
                .sql(
                    """
                    INSERT INTO inference_audit (id, occurred_at, trace_id, outcome, http_status)
                    VALUES (:id, :at, 'app-role-trace', 'SUCCEEDED', 200)
                    """.trimIndent(),
                ).param("id", insertedId)
                .param("at", dbNow.atOffset(ZoneOffset.UTC))
                .update()
            assertThatThrownBy {
                appJdbc.sql("UPDATE inference_audit SET outcome = 'X' WHERE id = :id").param("id", insertedId).update()
            }.isInstanceOf(Exception::class.java)
            assertThatThrownBy {
                appJdbc.sql("DELETE FROM inference_audit WHERE id = :id").param("id", expiredId).update()
            }.isInstanceOf(Exception::class.java)
            assertThatThrownBy { appJdbc.sql("TRUNCATE inference_audit").update() }
                .isInstanceOf(Exception::class.java)
            assertThatThrownBy { appJdbc.sql("SET ROLE ai_gateway_audit_purger").update() }
                .isInstanceOf(Exception::class.java)
        }

        private fun assertOwnerRoleAuditPermissions(expiredId: UUID) {
            assertThatThrownBy {
                ownerDb.sql("UPDATE inference_audit SET outcome = 'X' WHERE id = :id").param("id", expiredId).update()
            }.hasMessageContaining("append-only")
            assertThatThrownBy {
                ownerDb.sql("DELETE FROM inference_audit WHERE id = :id").param("id", expiredId).update()
            }.hasMessageContaining("append-only")
            assertThatThrownBy { ownerDb.sql("TRUNCATE inference_audit").update() }
                .hasMessageContaining("cannot be truncated")
        }

        private fun assertPurgerRoleAuditPermissions(
            dbNow: Instant,
            recentId: UUID,
            expiredId: UUID,
            recentTask: UUID,
            expiredTask: UUID,
        ) {
            val purgeDs = DriverManagerDataSource(accounts.url, accounts.purgerUser, accounts.purgerPassword)
            val purgeTx = TransactionTemplate(DataSourceTransactionManager(purgeDs))
            val purgeJdbc = JdbcClient.create(purgeDs)
            assertThatThrownBy {
                purgeTx.executeWithoutResult {
                    purgeJdbc.sql("SET LOCAL ROLE ai_gateway_audit_purger").update()
                    purgeJdbc
                        .sql(
                            """
                            INSERT INTO inference_audit (id, occurred_at, trace_id, outcome, http_status)
                            VALUES (:id, :at, 'purger-insert-blocked', 'SUCCEEDED', 200)
                            """.trimIndent(),
                        ).param("id", ids.next())
                        .param("at", dbNow.atOffset(ZoneOffset.UTC))
                        .update()
                }
            }.isInstanceOf(Exception::class.java)
            assertThatThrownBy {
                purgeTx.executeWithoutResult {
                    purgeJdbc.sql("SET LOCAL ROLE ai_gateway_audit_purger").update()
                    purgeJdbc.sql("UPDATE inference_audit SET outcome = 'X' WHERE id = :id").param("id", expiredId).update()
                }
            }.isInstanceOf(Exception::class.java)
            assertThatThrownBy {
                purgeTx.executeWithoutResult {
                    purgeJdbc.sql("SET LOCAL ROLE ai_gateway_audit_purger").update()
                    purgeJdbc.sql("TRUNCATE inference_audit").update()
                }
            }.isInstanceOf(Exception::class.java)
            assertThatThrownBy {
                purgeTx.executeWithoutResult {
                    purgeJdbc.sql("SET LOCAL ROLE ai_gateway_audit_purger").update()
                    purgeJdbc.sql("DELETE FROM inference_audit WHERE id = :id").param("id", recentId).update()
                }
            }.hasMessageContaining("append-only")

            assertThat(audit.purge()).isGreaterThanOrEqualTo(1)
            assertThat(auditRows(expiredTask)).isEmpty()
            assertThat(auditRows(recentTask)).hasSize(1)
        }

        @Suppress("LongParameterList")
        private fun permitContext(
            taskId: UUID,
            agentId: UUID,
            now: Instant,
            deadline: Instant = now.plusSeconds(300),
            activeUntil: Instant = now.plusSeconds(600),
            permitExpiresAt: Instant = now.plusSeconds(2),
            agentVersion: Long = 1L,
            agentKillSwitchGeneration: Long = 0L,
            globalKillSwitchGeneration: Long = 0L,
        ) = TaskDecision.Allowed(
            TaskContext(
                taskId = taskId,
                agentId = agentId,
                featureKey = "ai-agent.action",
                deadline = deadline,
                activeUntil = activeUntil,
                permitExpiresAt = permitExpiresAt,
                agentVersion = agentVersion,
                agentKillSwitchGeneration = agentKillSwitchGeneration,
                globalKillSwitchGeneration = globalKillSwitchGeneration,
            ),
        )

        private fun assertPersistenceRollback(
            failTable: String,
            providerFailure: ProviderOutcome.Unavailable?,
        ) {
            provider.reset()
            provider.failure = providerFailure
            val taskId = task(ids.next())
            val key = ids.next()
            val suffix = taskId.toString().replace("-", "_")
            val fnName = "fail_${failTable}_$suffix"
            val trgName = "trg_$fnName"
            val condition =
                if (failTable == "inference_audit") {
                    "NEW.task_id = '$taskId'::uuid AND NEW.outcome IN ('SUCCEEDED', 'PROVIDER_UNAVAILABLE', 'TIMED_OUT')"
                } else {
                    "NEW.task_id = '$taskId'::uuid"
                }
            ownerDb
                .sql(
                    """
                    CREATE FUNCTION $fnName() RETURNS trigger AS $$
                    BEGIN
                        IF $condition THEN
                            RAISE EXCEPTION 'simulated $failTable failure';
                        END IF;
                        RETURN NEW;
                    END;
                    $$ LANGUAGE plpgsql
                    """.trimIndent(),
                ).update()
            ownerDb
                .sql(
                    """
                    CREATE TRIGGER $trgName BEFORE INSERT ON $failTable
                        FOR EACH ROW EXECUTE FUNCTION $fnName()
                    """.trimIndent(),
                ).update()
            try {
                val first = call(body(taskId), key)
                assertProblem(first, 500, "INTERNAL_ERROR")
                assertThat(provider.calls.get()).isEqualTo(1)
                assertThat(attempts(taskId)).isZero()
                assertThat(auditRows(taskId)).isEmpty()
                val stored = idempotencyRow(key)
                assertThat(stored)
                    .isNotNull()
                    .containsEntry("state", "IN_PROGRESS")
                    .containsEntry("response_status", null)
                    .containsEntry("response_body", null)
            } finally {
                ownerDb.sql("DROP TRIGGER IF EXISTS $trgName ON $failTable").update()
                ownerDb.sql("DROP FUNCTION IF EXISTS $fnName()").update()
            }

            val retry = call(body(taskId), key)
            assertProblem(retry, 409, "IDEMPOTENCY_REQUEST_IN_PROGRESS")
            assertThat(provider.calls.get()).isEqualTo(1)
        }

        private fun slotCount(agent: UUID): Int =
            db
                .sql("SELECT count(*) FROM inference_slot WHERE agent_id = :agent")
                .param("agent", agent)
                .query(Int::class.java)
                .single()

        private fun awaitThreadState(
            thread: Thread,
            expected: Thread.State,
        ) {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (thread.state != expected && System.nanoTime() < until) Thread.onSpinWait()
            assertThat(thread.state).isEqualTo(expected)
        }

        private fun idempotencyRow(key: UUID): Map<String, Any?>? =
            db
                .sql("SELECT state, response_status, response_body FROM inference_idempotency WHERE idempotency_key = :key")
                .param("key", key)
                .query()
                .listOfRows()
                .singleOrNull()

        private fun awaitInterrupted() {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!provider.interrupted && System.nanoTime() < until) Thread.onSpinWait()
            assertThat(provider.interrupted).isTrue()
        }

        private fun task(agent: UUID): UUID = ids.next().also { tasks.allow(it, agent) }

        private fun body(
            task: UUID,
            input: String = "Select a candidate action.",
        ) = mapper.writeValueAsString(
            linkedMapOf(
                "taskId" to task.toString(),
                "featureKey" to "ai-agent.action",
                "modelId" to "mock:fixture-v1",
                "input" to input,
            ),
        )

        private fun call(
            body: String,
            key: UUID = ids.next(),
        ) = send(body, key.toString())

        private fun send(
            body: String,
            key: String?,
            token: String? = serviceToken,
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port/api/v1/internal/ai/inferences"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
            key?.let { request.header("Idempotency-Key", it) }
            token?.let { request.header("Authorization", "Bearer $it") }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun get(path: String): HttpResponse<String> =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port$path"))
                    .header("Authorization", "Bearer $serviceToken")
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )

        private fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body())

        private fun errors(response: HttpResponse<String>): List<String> {
            val errors = json(response)["errors"]
            return (0 until errors.size()).map { errors[it]["pointer"].asString() + ":" + errors[it]["code"].asString() }
        }

        private fun assertProblem(
            response: HttpResponse<String>,
            status: Int,
            code: String,
        ) {
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(status)
            assertThat(response.headers().firstValue("Content-Type").get()).startsWith("application/problem+json")
            assertThat(json(response)["code"].asString()).isEqualTo(code)
            assertThat(schemaErrors("Problem", response.body())).isEmpty()
        }

        private fun attempts(task: UUID) =
            db
                .sql("SELECT count(*) FROM inference_attempt WHERE task_id = :task")
                .param("task", task)
                .query(Int::class.java)
                .single()

        private fun auditRows(task: UUID) =
            db
                .sql("SELECT * FROM inference_audit WHERE task_id = :task ORDER BY occurred_at, id")
                .param("task", task)
                .query()
                .listOfRows()

        private fun schemaErrors(
            name: String,
            body: String,
        ): List<String> {
            val root = document.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
            root.put("\$schema", "https://json-schema.org/draft/2020-12/schema")
            root.put("\$ref", "#/components/schemas/$name")
            return registry.getSchema(root).validate(contractJson.readTree(body)).map { it.toString() }
        }

        companion object {
            private val document =
                com.fasterxml.jackson.dataformat.yaml
                    .YAMLMapper()
                    .readTree(File("../contracts/openapi/ai-gateway.openapi.yaml"))
            private val contractJson =
                com.fasterxml.jackson.databind
                    .ObjectMapper()
            private val registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = GatewayTestProperties.register(registry)
        }
    }
