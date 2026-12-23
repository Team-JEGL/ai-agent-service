package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.audit.AuditContext
import com.github.teamjegl.ai.agent.gateway.GatewayInferenceClient
import com.github.teamjegl.ai.agent.gateway.InferenceCall
import com.github.teamjegl.ai.agent.gateway.InferenceResult
import com.github.teamjegl.ai.agent.lifecycle.AgentService
import com.github.teamjegl.ai.agent.lifecycle.AgentStatus
import com.github.teamjegl.ai.agent.lifecycle.Extension
import com.github.teamjegl.ai.agent.lifecycle.KillSwitchService
import com.github.teamjegl.ai.agent.lifecycle.Registration
import com.github.teamjegl.ai.agent.task.TaskService
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.common.core.UuidV7Generator
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Blocking 5 (D-V41-29): Test-only 0-won virtual reward E2E verification.
 * Uses an isolated test-only PostgreSQL ledger table (`e2e_virtual_reward_ledger`) with
 * `CHECK (amount_minor = 0)` and `UNIQUE (occurrence_id, recipient_id, effect_slot)`.
 * Never touches real reward-service or asset-service paths.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AgentTestBeans::class)
class VirtualRewardE2eTest
    @Autowired
    constructor(
        private val agents: AgentService,
        private val killSwitches: KillSwitchService,
        private val tasks: TaskService,
        private val clock: TestClock,
        private val db: JdbcClient,
    ) {
        private val ids = UuidV7Generator()
        private val admin = ids.next()
        private val approver = ids.next()
        private val releaser = ids.next()
        private val start = Instant.parse("2026-12-14T00:00:00Z")
        private val gatewayCalls = AtomicInteger(0)
        private val migratorDb = AgentTestProperties.migratorJdbc()
        private lateinit var mockGateway: HttpServer
        private lateinit var gatewayClient: GatewayInferenceClient

        private data class VirtualGrantEntry(
            val id: UUID,
            val occurrenceId: UUID,
            val recipientId: UUID,
            val effectSlot: String,
            val taskKey: String,
            val agentId: UUID,
            val configVersion: Int,
            val inferenceId: UUID,
            val amountMinor: Long,
        )

        private data class StructuredDecision(
            val occurrenceId: UUID,
            val triggerId: String,
            val recipientId: UUID,
            val effectSlot: String,
            val amountMinor: Long,
        )

        @BeforeEach
        fun setup() {
            clock.now = start.plusSeconds(10)
            gatewayCalls.set(0)
            migratorDb
                .sql(
                    """
                    CREATE TABLE IF NOT EXISTS e2e_virtual_reward_ledger (
                        id UUID PRIMARY KEY,
                        occurrence_id UUID NOT NULL,
                        recipient_id UUID NOT NULL,
                        effect_slot TEXT NOT NULL,
                        task_key TEXT NOT NULL,
                        agent_id UUID NOT NULL,
                        config_version INT NOT NULL,
                        inference_id UUID NOT NULL,
                        amount_minor BIGINT NOT NULL CHECK (amount_minor = 0),
                        created_at TIMESTAMPTZ NOT NULL,
                        UNIQUE (occurrence_id, recipient_id, effect_slot)
                    )
                    """.trimIndent(),
                ).update()
            migratorDb.sql("GRANT SELECT, INSERT ON e2e_virtual_reward_ledger TO ai_agent_app").update()
            migratorDb.sql("DELETE FROM e2e_virtual_reward_ledger").update()

            mockGateway =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/api/v1/internal/ai/inferences") { exchange ->
                        gatewayCalls.incrementAndGet()
                        val inferenceId = ids.next()
                        val responseBody =
                            """{"inferenceId":"$inferenceId","modelId":"mock:fixture-v1",""" +
                                """"output":"Mock inference completed.",""" +
                                """"usage":{"inputTokens":5,"outputTokens":4,"cachedInputTokens":0,"reasoningTokens":0},""" +
                                """"cost":{"amountMinor":0}}"""
                        val bytes = responseBody.toByteArray()
                        exchange.responseHeaders.set("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                        exchange.close()
                    }
                    start()
                }
            gatewayClient =
                GatewayInferenceClient(
                    properties =
                        AgentProperties(
                            security = AgentProperties.Security(issuer = "http://issuer.invalid"),
                            gateway = AgentProperties.Gateway(baseUrl = "http://127.0.0.1:${mockGateway.address.port}"),
                        ),
                    tokens = ServiceTokenProvider { "test-gateway-token" },
                    clock = clock,
                    mapper = JsonMapper.builder().build(),
                )
        }

        @AfterEach
        fun tearDown() {
            mockGateway.stop(0)
            if (killSwitches.global().engaged) {
                val request = killSwitches.requestGlobalRelease("INCIDENT_RESOLVED", AuditContext(admin))
                killSwitches.approveRelease(request.id, AuditContext(approver))
                killSwitches.releaseGlobal("INCIDENT_RESOLVED", request.id, AuditContext(releaser))
            }
        }

        @Test
        fun `0-won virtual grant E2E is idempotent across exact retries, configVersion changes and concurrency`() {
            val agent = agents.register(Registration(AgentTestProperties.provisionedUser(), 1, start, start + Duration.ofHours(2)))
            val occurrenceId = ids.next()
            val recipientId = ids.next()
            val decision = StructuredDecision(occurrenceId, "quest-welcome", recipientId, "slot-1", 0L)

            // 1. Initial E2E grant succeeds via local mock Gateway (cost = 0, zero external calls).
            val first = executeVirtualGrant(agent.id, decision)
            assertThat(first.amountMinor).isZero()
            assertThat(first.configVersion).isEqualTo(1)
            assertThat(gatewayCalls.get()).isEqualTo(1)
            assertThat(ledgerCount(occurrenceId, recipientId, "slot-1")).isEqualTo(1L)

            // 2. Exact retry with same (occurrenceId, recipientId, effectSlot) returns existing entry (1 row).
            val exactRetry = executeVirtualGrant(agent.id, decision)
            assertThat(exactRetry).isEqualTo(first)
            assertThat(ledgerCount(occurrenceId, recipientId, "slot-1")).isEqualTo(1L)

            // 3. Retry after changing configVersion and obtaining a new inferenceId still returns existing entry.
            agents.extend(agent.id, Extension(configVersion = 2, activeUntil = start + Duration.ofHours(4)))
            val afterConfigChange = executeVirtualGrant(agent.id, decision)
            assertThat(afterConfigChange).isEqualTo(first)
            assertThat(afterConfigChange.configVersion).isEqualTo(1)
            assertThat(afterConfigChange.inferenceId).isEqualTo(first.inferenceId)
            assertThat(ledgerCount(occurrenceId, recipientId, "slot-1")).isEqualTo(1L)

            // 4. Concurrent attempts with a fresh grant key produce exactly 1 row.
            val concurrentOccurrence = ids.next()
            val concurrentDecision = StructuredDecision(concurrentOccurrence, "quest-race", recipientId, "slot-race", 0L)
            val threads = 8
            val ready = CountDownLatch(threads)
            val go = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val futures =
                    (1..threads).map {
                        pool.submit(
                            Callable {
                                ready.countDown()
                                assertThat(go.await(10, TimeUnit.SECONDS)).isTrue()
                                executeVirtualGrant(agent.id, concurrentDecision)
                            },
                        )
                    }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue()
                go.countDown()
                val results = futures.map { it.get(30, TimeUnit.SECONDS) }
                assertThat(results.map { it.id }.distinct()).hasSize(1)
                assertThat(ledgerCount(concurrentOccurrence, recipientId, "slot-race")).isEqualTo(1L)
            } finally {
                pool.shutdownNow()
            }
        }

        @Test
        fun `virtual grants for one occurrence stay isolated by recipient and effect slot on retry`() {
            val agent = agents.register(Registration(AgentTestProperties.provisionedUser(), 1, start, start + Duration.ofHours(2)))
            val base = StructuredDecision(ids.next(), "quest-welcome", ids.next(), "slot-1", 0L)
            val decisions = listOf(base, base.copy(recipientId = ids.next()), base.copy(effectSlot = "slot-2"))
            val entries = decisions.associateWith { executeVirtualGrant(agent.id, it) }

            assertThat(entries.values.map { it.id }).hasSize(3).doesNotHaveDuplicates()
            entries.forEach { (decision, entry) ->
                assertThat(entry.occurrenceId).isEqualTo(decision.occurrenceId)
                assertThat(entry.recipientId).isEqualTo(decision.recipientId)
                assertThat(entry.effectSlot).isEqualTo(decision.effectSlot)
                assertThat(executeVirtualGrant(agent.id, decision)).isEqualTo(entry)
                assertThat(ledgerCount(decision.occurrenceId, decision.recipientId, decision.effectSlot)).isEqualTo(1L)
            }
            assertThat(totalLedgerCount()).isEqualTo(3L)
        }

        @Test
        fun `non-zero amounts are rejected both in code and by the DB CHECK constraint`() {
            val agent = agents.register(Registration(AgentTestProperties.provisionedUser(), 1, start, start + Duration.ofHours(1)))
            val occurrenceId = ids.next()
            val recipientId = ids.next()

            assertThatThrownBy {
                executeVirtualGrant(agent.id, StructuredDecision(occurrenceId, "quest-paid", recipientId, "slot-paid", 100L))
            }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy {
                executeVirtualGrant(agent.id, StructuredDecision(occurrenceId, "quest-neg", recipientId, "slot-neg", -1L))
            }.isInstanceOf(IllegalArgumentException::class.java)
            assertThat(totalLedgerCount()).isZero()

            // Direct DB insert with non-zero amount fails CHECK (amount_minor = 0).
            assertThatThrownBy {
                db
                    .sql(
                        """
                        INSERT INTO e2e_virtual_reward_ledger (
                            id, occurrence_id, recipient_id, effect_slot, task_key, agent_id,
                            config_version, inference_id, amount_minor, created_at
                        ) VALUES (:id, :occ, :rec, 'slot-paid', 'key', :agent, 1, :inf, 50, :at)
                        """.trimIndent(),
                    ).param("id", ids.next())
                    .param("occ", occurrenceId)
                    .param("rec", recipientId)
                    .param("agent", agent.id)
                    .param("inf", ids.next())
                    .param("at", clock.instant().atOffset(ZoneOffset.UTC))
                    .update()
            }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertThat(totalLedgerCount()).isZero()
        }

        @Test
        fun `activity period expiry, offline state and kill switches block new virtual grants`() {
            val agent = agents.register(Registration(AgentTestProperties.provisionedUser(), 1, start, start + Duration.ofMinutes(30)))
            val recipientId = ids.next()

            // 1. Agent Kill Switch blocks pre-effect permit recheck -> 0 ledger rows.
            val taskBeforeAgentKill = tasks.open(agent.id, FEATURE_KEY)
            killSwitches.engageAgent(agent.id, "ABUSE_REPORT", AuditContext(admin))
            assertThatThrownBy {
                applyDecisionWithPreEffectPermit(
                    agent.id,
                    taskBeforeAgentKill.id,
                    StructuredDecision(ids.next(), "quest-ks-agent", recipientId, "slot-ks-1", 0L),
                )
            }.isInstanceOf(ProblemException::class.java).hasMessage("AI_TASK_NOT_PERMITTED")
            assertThat(totalLedgerCount()).isZero()

            val agentReq = killSwitches.requestAgentRelease("INCIDENT_RESOLVED", AuditContext(admin), agent.id)
            killSwitches.approveRelease(agentReq.id, AuditContext(approver))
            killSwitches.releaseAgent(agent.id, "INCIDENT_RESOLVED", agentReq.id, AuditContext(releaser))

            // 2. Global Kill Switch blocks pre-effect permit recheck -> 0 ledger rows.
            val taskBeforeGlobalKill = tasks.open(agent.id, FEATURE_KEY)
            killSwitches.engageGlobal("INCIDENT", AuditContext(admin))
            assertThatThrownBy {
                applyDecisionWithPreEffectPermit(
                    agent.id,
                    taskBeforeGlobalKill.id,
                    StructuredDecision(ids.next(), "quest-ks-global", recipientId, "slot-ks-2", 0L),
                )
            }.isInstanceOf(ProblemException::class.java).hasMessage("AI_TASK_NOT_PERMITTED")
            assertThat(totalLedgerCount()).isZero()

            val globalReq = killSwitches.requestGlobalRelease("INCIDENT_RESOLVED", AuditContext(admin))
            killSwitches.approveRelease(globalReq.id, AuditContext(approver))
            killSwitches.releaseGlobal("INCIDENT_RESOLVED", globalReq.id, AuditContext(releaser))

            // 3. Activity period expiry BEFORE expireDue() (still ACTIVE in DB) blocks open and permit -> 0 rows.
            val taskBeforeExpiry = tasks.open(agent.id, FEATURE_KEY)
            clock.now = start + Duration.ofMinutes(30)
            assertThat(agents.get(agent.id).status).isEqualTo(AgentStatus.ACTIVE)
            assertThatThrownBy {
                applyDecisionWithPreEffectPermit(
                    agent.id,
                    taskBeforeExpiry.id,
                    StructuredDecision(ids.next(), "quest-exp-pre", recipientId, "slot-exp-1", 0L),
                )
            }.isInstanceOf(ProblemException::class.java).hasMessage("AI_TASK_NOT_PERMITTED")
            assertThatThrownBy {
                executeVirtualGrant(agent.id, StructuredDecision(ids.next(), "quest-exp-open", recipientId, "slot-exp-2", 0L))
            }.isInstanceOf(ProblemException::class.java).hasMessage("AI_TASK_NOT_PERMITTED")
            assertThat(totalLedgerCount()).isZero()

            // 4. After expireDue() -> OFFLINE, new tasks and effects stay blocked -> 0 rows.
            assertThat(agents.expireDue()).isGreaterThanOrEqualTo(1)
            assertThat(agents.get(agent.id).status).isEqualTo(AgentStatus.OFFLINE)
            assertThatThrownBy {
                executeVirtualGrant(agent.id, StructuredDecision(ids.next(), "quest-offline", recipientId, "slot-offline", 0L))
            }.isInstanceOf(ProblemException::class.java).hasMessage("AI_TASK_NOT_PERMITTED")
            assertThat(totalLedgerCount()).isZero()
        }

        private fun KillSwitchService.requestAgentRelease(
            reasonCode: String,
            context: AuditContext,
            agentId: UUID,
        ) = requestAgentRelease(agentId, reasonCode, context)

        private fun executeVirtualGrant(
            agentId: UUID,
            decision: StructuredDecision,
        ): VirtualGrantEntry {
            val task = tasks.open(agentId, FEATURE_KEY)
            return applyDecisionWithPreEffectPermit(agentId, task.id, decision)
        }

        private fun applyDecisionWithPreEffectPermit(
            agentId: UUID,
            taskId: UUID,
            decision: StructuredDecision,
        ): VirtualGrantEntry {
            require(decision.amountMinor == 0L) { "Virtual reward E2E only permits 0-won grants" }
            val agent = agents.get(agentId)
            val result =
                gatewayClient.infer(
                    InferenceCall(
                        taskId = taskId,
                        featureKey = FEATURE_KEY,
                        modelId = "mock:fixture-v1",
                        input = "evaluate:${decision.occurrenceId}:${decision.effectSlot}",
                        key = ids.next(),
                        deadline = clock.instant().plusSeconds(30),
                    ),
                )
            assertThat(result).isInstanceOf(InferenceResult.Completed::class.java)
            val completed = result as InferenceResult.Completed
            val costNode = completed.body.get("cost")
            assertThat(costNode).isNotNull()
            assertThat(costNode.isObject).isTrue()
            val amountMinorNode = costNode.get("amountMinor")
            assertThat(amountMinorNode).isNotNull()
            assertThat(amountMinorNode.isIntegralNumber).isTrue()
            assertThat(amountMinorNode.longValue()).isZero()

            // Authoritative pre-effect permit recheck before recording the virtual grant.
            val permit = tasks.permit(taskId, FEATURE_KEY)
            assertThat(permit.agentId).isEqualTo(agentId)

            return recordVirtualGrant(agentId, agent.configVersion, completed.inferenceId, decision)
        }

        private fun recordVirtualGrant(
            agentId: UUID,
            configVersion: Int,
            inferenceId: UUID,
            decision: StructuredDecision,
        ): VirtualGrantEntry {
            val taskKey = "${decision.occurrenceId}:${decision.triggerId}:${decision.recipientId}:${decision.effectSlot}"
            db
                .sql(
                    """
                    INSERT INTO e2e_virtual_reward_ledger (
                        id, occurrence_id, recipient_id, effect_slot, task_key, agent_id,
                        config_version, inference_id, amount_minor, created_at
                    ) VALUES (
                        :id, :occ, :rec, :slot, :taskKey, :agentId, :configVersion, :inferenceId, :amount, :at
                    )
                    ON CONFLICT (occurrence_id, recipient_id, effect_slot) DO NOTHING
                    """.trimIndent(),
                ).param("id", ids.next())
                .param("occ", decision.occurrenceId)
                .param("rec", decision.recipientId)
                .param("slot", decision.effectSlot)
                .param("taskKey", taskKey)
                .param("agentId", agentId)
                .param("configVersion", configVersion)
                .param("inferenceId", inferenceId)
                .param("amount", decision.amountMinor)
                .param("at", clock.instant().atOffset(ZoneOffset.UTC))
                .update()

            return db
                .sql(
                    """
                    SELECT id, occurrence_id, recipient_id, effect_slot, task_key, agent_id,
                        config_version, inference_id, amount_minor
                    FROM e2e_virtual_reward_ledger
                    WHERE occurrence_id = :occ AND recipient_id = :rec AND effect_slot = :slot
                    """.trimIndent(),
                ).param("occ", decision.occurrenceId)
                .param("rec", decision.recipientId)
                .param("slot", decision.effectSlot)
                .query { row, _ ->
                    VirtualGrantEntry(
                        id = row.getObject("id", UUID::class.java),
                        occurrenceId = row.getObject("occurrence_id", UUID::class.java),
                        recipientId = row.getObject("recipient_id", UUID::class.java),
                        effectSlot = row.getString("effect_slot"),
                        taskKey = row.getString("task_key"),
                        agentId = row.getObject("agent_id", UUID::class.java),
                        configVersion = row.getInt("config_version"),
                        inferenceId = row.getObject("inference_id", UUID::class.java),
                        amountMinor = row.getLong("amount_minor"),
                    )
                }.single()
        }

        private fun ledgerCount(
            occurrenceId: UUID,
            recipientId: UUID,
            effectSlot: String,
        ): Long =
            db
                .sql(
                    """
                    SELECT COUNT(*) FROM e2e_virtual_reward_ledger
                    WHERE occurrence_id = :occ AND recipient_id = :rec AND effect_slot = :slot
                    """.trimIndent(),
                ).param("occ", occurrenceId)
                .param("rec", recipientId)
                .param("slot", effectSlot)
                .query(Long::class.java)
                .single()

        private fun totalLedgerCount(): Long = db.sql("SELECT COUNT(*) FROM e2e_virtual_reward_ledger").query(Long::class.java).single()

        companion object {
            private const val FEATURE_KEY = "ai-agent.virtual-reward"

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = AgentTestProperties.register(registry)
        }
    }
