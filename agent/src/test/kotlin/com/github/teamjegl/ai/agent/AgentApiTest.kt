package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.audit.AuditContext
import com.github.teamjegl.ai.agent.event.AgentEvents
import com.github.teamjegl.ai.agent.lifecycle.AgentService
import com.github.teamjegl.ai.agent.lifecycle.KillSwitchService
import com.github.teamjegl.ai.agent.task.TaskService
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestIssuer
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AgentTestBeans::class)
@Suppress("TooManyFunctions")
class AgentApiTest
    @Autowired
    constructor(
        private val agents: AgentService,
        private val killSwitches: KillSwitchService,
        private val tasks: TaskService,
        private val clock: TestClock,
        private val db: JdbcClient,
        private val mapper: ObjectMapper,
        @LocalServerPort private val port: Int,
    ) {
        private val ids = UuidV7Generator()
        private val http = HttpClient.newHttpClient()
        private val admin = ids.next()
        private val approver = ids.next()
        private val releaser = ids.next()
        private val adminToken = TestIssuer.user(admin, "ai.agent:admin", "ai-agent-service", roles = listOf("ADMIN"))
        private val approverToken =
            TestIssuer.user(approver, "ai.kill-switch:approve", "ai-agent-service", roles = listOf("ADMIN"))
        private val selfApproverToken =
            TestIssuer.user(admin, "ai.kill-switch:approve", "ai-agent-service", roles = listOf("ADMIN"))
        private val releaserToken =
            TestIssuer.user(releaser, "ai.kill-switch:release", "ai-agent-service", roles = listOf("ADMIN"))
        private val gatewayToken = TestIssuer.service("svc-ai-gateway", "ai.task:read", "ai-agent-service")
        private val start = Instant.parse("2026-12-14T00:00:00Z")

        @BeforeEach
        fun reset() {
            clock.now = start.plusSeconds(10)
        }

        @AfterEach
        fun releaseGlobalSwitch() {
            if (killSwitches.global().engaged) {
                val request = killSwitches.requestGlobalRelease("INCIDENT_RESOLVED", AuditContext(admin))
                killSwitches.approveRelease(request.id, AuditContext(approver))
                killSwitches.releaseGlobal("INCIDENT_RESOLVED", request.id, AuditContext(releaser))
            }
        }

        @Test
        fun `registration creates an active agent with version 1 and a created event`() {
            val user = AgentTestProperties.provisionedUser()
            val created = register(user, until = start + Duration.ofDays(1))
            assertThat(created.statusCode()).isEqualTo(201)
            val body = json(created)
            assertThat(body["status"].asString()).isEqualTo("ACTIVE")
            assertThat(body["version"].asLong()).isEqualTo(1)
            assertThat(body["killSwitch"]["engaged"].asBoolean()).isFalse()
            assertThat(body["killSwitch"]["reasonCode"].isNull).isTrue()
            assertThat(body["killSwitch"]["generation"].asLong()).isEqualTo(0)
            val agentId = body["agentId"].asString()
            assertThat(json(send("GET", "/api/v1/admin/ai/agents/$agentId"))).isEqualTo(body)

            val events = events(agentId)
            assertThat(events.map { it.first }).containsExactly(AgentEvents.CREATED)
            assertThat(EventContract.errors(AgentEvents.CREATED, events[0].second)).isEmpty()
            assertThat(mapper.readTree(events[0].second)["data"]["version"].asLong()).isEqualTo(1)

            assertProblem(register(user, until = start + Duration.ofDays(1)), 409, "AI_AGENT_ALREADY_EXISTS")
            val ended = register(AgentTestProperties.provisionedUser(), from = start - Duration.ofHours(1), until = start)
            assertProblem(ended, 409, "AI_AGENT_PERIOD_ENDED")
            // AMC-U1: a user without a ready AI account and profile cannot become an agent.
            assertProblem(register(ids.next(), until = start + Duration.ofDays(1)), 409, "AI_USER_NOT_PROVISIONED")
            assertProblem(send("GET", "/api/v1/admin/ai/agents/${ids.next()}"), 404, "RESOURCE_NOT_FOUND")
            assertProblem(send("GET", "/api/v1/admin/ai/agents/not-an-id"), 404, "RESOURCE_NOT_FOUND")
        }

        @Test
        fun `registration input is validated`() {
            val invalid =
                send(
                    "POST",
                    "/api/v1/admin/ai/agents",
                    """{"userId":"x","configVersion":0,"activeFrom":"2026-12-14T00:00:00+09:00","extra":1}""",
                )
            assertProblem(invalid, 400, "VALIDATION_FAILED")
            val errors = json(invalid)["errors"]
            val list = (0 until errors.size()).map { errors[it]["pointer"].asString() + ":" + errors[it]["code"].asString() }
            assertThat(list).containsExactlyInAnyOrder(
                "/extra:UNKNOWN_FIELD",
                "/userId:INVALID_FORMAT",
                "/configVersion:INVALID_FORMAT",
                "/activeFrom:INVALID_FORMAT",
                "/activeUntil:REQUIRED",
            )
            val reversed = register(AgentTestProperties.provisionedUser(), from = start, until = start.minusSeconds(1))
            assertProblem(reversed, 400, "VALIDATION_FAILED")
            assertProblem(send("POST", "/api/v1/admin/ai/agents", "[]"), 400, "VALIDATION_FAILED")
            assertProblem(send("POST", "/api/v1/admin/ai/agents", "{"), 400, "VALIDATION_FAILED")
        }

        @Test
        fun `expiry moves the agent offline once and an approved extension reactivates it`() {
            val agentId = agentId(register(AgentTestProperties.provisionedUser(), until = start + Duration.ofHours(1)))

            clock.now = start + Duration.ofHours(1)
            assertThat(agents.expireDue()).isGreaterThanOrEqualTo(1)
            assertThat(agents.expireDue()).isZero()
            val offline = json(send("GET", "/api/v1/admin/ai/agents/$agentId"))
            assertThat(offline["status"].asString()).isEqualTo("OFFLINE")
            assertThat(offline["version"].asLong()).isEqualTo(2)

            val stale = extend(agentId, 1, start + Duration.ofHours(5))
            assertProblem(stale, 409, "AI_AGENT_CONFIG_VERSION_STALE")
            assertProblem(extend(agentId, 2, start - Duration.ofHours(1)), 400, "VALIDATION_FAILED")

            val extended = extend(agentId, 2, start + Duration.ofHours(5))
            assertThat(extended.statusCode()).isEqualTo(200)
            assertThat(json(extended)["status"].asString()).isEqualTo("ACTIVE")
            assertThat(json(extended)["version"].asLong()).isEqualTo(3)
            val retry = extend(agentId, 2, start + Duration.ofHours(5))
            assertThat(json(retry)).isEqualTo(json(extended))

            // Extending an active agent changes the period only.
            val further = json(extend(agentId, 3, start + Duration.ofHours(9)))
            assertThat(further["version"].asLong()).isEqualTo(3)
            assertThat(further["configVersion"].asInt()).isEqualTo(3)

            val events = events(agentId)
            assertThat(events.map { it.first })
                .containsExactly(AgentEvents.CREATED, AgentEvents.OFFLINE, AgentEvents.REACTIVATED)
            events.forEach { (type, payload) -> assertThat(EventContract.errors(type, payload)).isEmpty() }
            assertThat(events.map { mapper.readTree(it.second)["data"]["version"].asLong() }).containsExactly(1, 2, 3)
            assertThat(mapper.readTree(events[1].second)["data"]["reason"].asString()).isEqualTo("PERIOD_EXPIRED")
            assertProblem(extend(ids.next().toString(), 2, start + Duration.ofHours(5)), 404, "RESOURCE_NOT_FOUND")
        }

        @Test
        fun `an extension that does not cover now keeps the agent offline`() {
            val agentId = agentId(register(AgentTestProperties.provisionedUser(), until = start + Duration.ofHours(1)))
            clock.now = start + Duration.ofHours(3)
            agents.expireDue()
            val later = json(extend(agentId, 2, start + Duration.ofHours(2)))
            assertThat(later["status"].asString()).isEqualTo("OFFLINE")
            assertThat(later["version"].asLong()).isEqualTo(2)
            assertThat(events(agentId)).hasSize(2)
        }

        @Test
        fun `inference permit returns all 9 fence fields and caps deadline by activeUntil`() {
            // Agent ends 30 seconds after start (20s after clock.now = start + 10s), before task's 5m TTL.
            val activeUntil = start.plusSeconds(30)
            val agentId = UUID.fromString(agentId(register(AgentTestProperties.provisionedUser(), until = activeUntil)))
            val task = tasks.open(agentId, "ai-agent.action")
            val permitResponse = permit(task.id, "ai-agent.action")
            assertThat(permitResponse.statusCode()).isEqualTo(200)
            val body = json(permitResponse)
            val expectedGlobalGen = killSwitches.global().generation
            assertThat(body["taskId"].asString()).isEqualTo(task.id.toString())
            assertThat(body["agentId"].asString()).isEqualTo(agentId.toString())
            assertThat(body["featureKey"].asString()).isEqualTo("ai-agent.action")
            assertThat(body["deadline"].asString()).isEqualTo(activeUntil.toString())
            assertThat(body["activeUntil"].asString()).isEqualTo(activeUntil.toString())
            assertThat(body["permitExpiresAt"].asString()).isEqualTo(clock.now.plusSeconds(2).toString())
            assertThat(body["agentVersion"].asLong()).isEqualTo(1)
            assertThat(body["agentKillSwitchGeneration"].asLong()).isEqualTo(0)
            assertThat(body["globalKillSwitchGeneration"].asLong()).isEqualTo(expectedGlobalGen)

            // When only 1s remains before activeUntil, permitExpiresAt is capped at activeUntil.
            clock.now = activeUntil.minusSeconds(1)
            val nearExpiry = json(permit(task.id, "ai-agent.action"))
            assertThat(nearExpiry["permitExpiresAt"].asString()).isEqualTo(activeUntil.toString())
            assertThat(nearExpiry["deadline"].asString()).isEqualTo(activeUntil.toString())

            assertProblem(permit(task.id, "other.feature"), 409, "AI_TASK_NOT_PERMITTED")
            assertProblem(permit(ids.next(), "ai-agent.action"), 404, "RESOURCE_NOT_FOUND")
        }

        @Test
        fun `agent kill switch engage, two-person release approval, generation tracking and audit work`() {
            val agentId = UUID.fromString(agentId(register(AgentTestProperties.provisionedUser(), until = start + Duration.ofHours(1))))
            val task = tasks.open(agentId, "ai-agent.action")

            // Engage agent kill switch (generation 0 -> 1) and verify idempotency on repeat engage.
            val killed =
                send("PUT", "/api/v1/admin/ai/agents/$agentId/kill-switch", """{"engaged":true,"reasonCode":"ABUSE_REPORT"}""")
            assertThat(killed.statusCode()).isEqualTo(200)
            assertThat(json(killed)["killSwitch"]["engaged"].asBoolean()).isTrue()
            assertThat(json(killed)["killSwitch"]["reasonCode"].asString()).isEqualTo("ABUSE_REPORT")
            assertThat(json(killed)["killSwitch"]["generation"].asLong()).isEqualTo(1)
            val repeatKill =
                send("PUT", "/api/v1/admin/ai/agents/$agentId/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT"}""")
            assertThat(json(repeatKill)["killSwitch"]["generation"].asLong()).isEqualTo(1)
            assertProblem(permit(task.id, "ai-agent.action"), 409, "AI_TASK_NOT_PERMITTED")

            // Request -> Approve -> Release agent kill switch; generation stays 1 after release.
            val agentReq =
                send("POST", "/api/v1/admin/ai/agents/$agentId/kill-switch/release-requests", """{"reasonCode":"INCIDENT_RESOLVED"}""")
            assertThat(agentReq.statusCode()).isEqualTo(201)
            val agentRef = json(agentReq)["approvalRef"].asString()
            assertThat(json(agentReq)["scopeType"].asString()).isEqualTo("AGENT")
            assertThat(json(agentReq)["agentId"].asString()).isEqualTo(agentId.toString())
            assertThat(json(agentReq)["generation"].asLong()).isEqualTo(1)
            assertThat(json(agentReq)["status"].asString()).isEqualTo("PENDING")

            val agentApproved =
                send("POST", "/api/v1/admin/ai/kill-switch/release-requests/$agentRef/approve", token = approverToken)
            assertThat(agentApproved.statusCode()).isEqualTo(200)
            assertThat(json(agentApproved)["status"].asString()).isEqualTo("APPROVED")
            assertThat(json(agentApproved)["approvedBy"].asString()).isEqualTo(approver.toString())

            val agentReleased =
                send(
                    "PUT",
                    "/api/v1/admin/ai/agents/$agentId/kill-switch",
                    """{"engaged":false,"reasonCode":"INCIDENT_RESOLVED","approvalRef":"$agentRef"}""",
                    token = releaserToken,
                )
            assertThat(agentReleased.statusCode()).isEqualTo(200)
            assertThat(json(agentReleased)["killSwitch"]["engaged"].asBoolean()).isFalse()
            assertThat(json(agentReleased)["killSwitch"]["generation"].asLong()).isEqualTo(1)

            val permitAfter = json(permit(task.id, "ai-agent.action"))
            assertThat(permitAfter["agentKillSwitchGeneration"].asLong()).isEqualTo(1)

            val agentAudits =
                db
                    .sql("SELECT action, generation FROM ai_admin_audit WHERE target_id = :id ORDER BY occurred_at, id")
                    .param("id", agentId.toString())
                    .query { row, _ -> row.getString("action") to row.getLong("generation") }
                    .list()
            assertThat(agentAudits).containsExactly(
                "AGENT_KILL_SWITCH_ENGAGED" to 1L,
                "KILL_SWITCH_RELEASE_REQUESTED" to 1L,
                "KILL_SWITCH_RELEASE_APPROVED" to 1L,
                "AGENT_KILL_SWITCH_RELEASED" to 1L,
            )
        }

        @Test
        fun `global kill switch engage, two-person release approval and permit generation tracking work`() {
            val agentId = UUID.fromString(agentId(register(AgentTestProperties.provisionedUser(), until = start + Duration.ofHours(1))))
            val task = tasks.open(agentId, "ai-agent.action")
            val initialGlobalGen = killSwitches.global().generation

            val globalEngaged = send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT"}""")
            assertThat(globalEngaged.statusCode()).isEqualTo(200)
            assertThat(json(globalEngaged)["engaged"].asBoolean()).isTrue()
            assertThat(json(globalEngaged)["reasonCode"].asString()).isEqualTo("INCIDENT")
            assertThat(json(globalEngaged)["generation"].asLong()).isEqualTo(initialGlobalGen + 1)
            assertThat(json(send("GET", "/api/v1/admin/ai/kill-switch"))["reasonCode"].asString()).isEqualTo("INCIDENT")
            assertProblem(permit(task.id, "ai-agent.action"), 409, "AI_TASK_NOT_PERMITTED")

            val globalReq =
                send("POST", "/api/v1/admin/ai/kill-switch/release-requests", """{"reasonCode":"RISK_MITIGATED"}""")
            assertThat(globalReq.statusCode()).isEqualTo(201)
            val globalRef = json(globalReq)["approvalRef"].asString()
            val globalApproved =
                send("POST", "/api/v1/admin/ai/kill-switch/release-requests/$globalRef/approve", token = approverToken)
            assertThat(globalApproved.statusCode()).isEqualTo(200)
            val globalReleased =
                send(
                    "PUT",
                    "/api/v1/admin/ai/kill-switch",
                    """{"engaged":false,"reasonCode":"RISK_MITIGATED","approvalRef":"$globalRef"}""",
                    token = releaserToken,
                )
            assertThat(globalReleased.statusCode()).isEqualTo(200)
            assertThat(json(globalReleased)["engaged"].asBoolean()).isFalse()
            assertThat(json(globalReleased)["generation"].asLong()).isEqualTo(initialGlobalGen + 1)

            val permitAfter = json(permit(task.id, "ai-agent.action"))
            assertThat(permitAfter["globalKillSwitchGeneration"].asLong()).isEqualTo(initialGlobalGen + 1)

            // Period expiry still blocks permit without waiting for expireDue().
            clock.now = start + Duration.ofHours(1)
            assertProblem(permit(task.id, "ai-agent.action"), 409, "AI_TASK_NOT_PERMITTED")
        }

        @Test
        fun `kill switch validation rejects bad reason codes and approvalRef`() {
            val randomRef = ids.next()

            assertProblem(send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":"yes"}"""), 400, "VALIDATION_FAILED")
            assertProblem(send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true}"""), 400, "VALIDATION_FAILED")
            assertProblem(
                send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"free form text"}"""),
                400,
                "VALIDATION_FAILED",
            )
            assertProblem(
                send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT_RESOLVED"}"""),
                400,
                "VALIDATION_FAILED",
            )
            assertProblem(
                send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT","approvalRef":"$randomRef"}"""),
                400,
                "VALIDATION_FAILED",
            )
            assertProblem(
                send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":false,"reasonCode":"INCIDENT_RESOLVED"}""", releaserToken),
                400,
                "VALIDATION_FAILED",
            )
            assertProblem(
                send(
                    "PUT",
                    "/api/v1/admin/ai/kill-switch",
                    """{"engaged":false,"reasonCode":"INCIDENT","approvalRef":"$randomRef"}""",
                    releaserToken,
                ),
                400,
                "VALIDATION_FAILED",
            )
        }

        @Test
        fun `kill switch enforces separate scopes and rejects release when not engaged`() {
            val agentId = UUID.fromString(agentId(register(AgentTestProperties.provisionedUser(), until = start + Duration.ofHours(2))))
            val randomRef = ids.next()

            assertProblem(
                send(
                    "PUT",
                    "/api/v1/admin/ai/kill-switch",
                    """{"engaged":false,"reasonCode":"INCIDENT_RESOLVED","approvalRef":"$randomRef"}""",
                    token = adminToken,
                ),
                403,
                "AUTH_INSUFFICIENT_SCOPE",
            )
            assertProblem(
                send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT"}""", token = releaserToken),
                403,
                "AUTH_INSUFFICIENT_SCOPE",
            )
            assertProblem(
                send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT"}""", token = approverToken),
                403,
                "AUTH_INSUFFICIENT_SCOPE",
            )
            assertProblem(
                send("POST", "/api/v1/admin/ai/kill-switch/release-requests", """{"reasonCode":"INCIDENT_RESOLVED"}""", releaserToken),
                403,
                "AUTH_INSUFFICIENT_SCOPE",
            )

            assertProblem(
                send("POST", "/api/v1/admin/ai/kill-switch/release-requests", """{"reasonCode":"INCIDENT_RESOLVED"}"""),
                409,
                "KILL_SWITCH_NOT_ENGAGED",
            )
            assertProblem(
                send("POST", "/api/v1/admin/ai/agents/$agentId/kill-switch/release-requests", """{"reasonCode":"INCIDENT_RESOLVED"}"""),
                409,
                "KILL_SWITCH_NOT_ENGAGED",
            )
            assertProblem(
                releaseGlobal("INCIDENT_RESOLVED", randomRef.toString()),
                409,
                "KILL_SWITCH_NOT_ENGAGED",
            )
            assertProblem(
                send("PUT", "/api/v1/admin/ai/agents/${ids.next()}/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT"}"""),
                404,
                "RESOURCE_NOT_FOUND",
            )
        }

        @Test
        fun `kill switch release rejects self-approval at service and DB layers`() {
            send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT"}""")
            val pendingRef =
                json(send("POST", "/api/v1/admin/ai/kill-switch/release-requests", """{"reasonCode":"INCIDENT_RESOLVED"}"""))["approvalRef"]
                    .asString()

            assertProblem(
                send("POST", "/api/v1/admin/ai/kill-switch/release-requests/$pendingRef/approve", token = adminToken),
                403,
                "AUTH_INSUFFICIENT_SCOPE",
            )
            assertProblem(
                send("POST", "/api/v1/admin/ai/kill-switch/release-requests/$pendingRef/approve", token = selfApproverToken),
                403,
                "KILL_SWITCH_SELF_APPROVAL_FORBIDDEN",
            )
            assertThatThrownBy {
                db
                    .sql("UPDATE ai_kill_switch_release_approval SET approved_by = requested_by WHERE id = :id")
                    .param("id", UUID.fromString(pendingRef))
                    .update()
            }.isInstanceOf(DataIntegrityViolationException::class.java)
            assertProblem(
                send("POST", "/api/v1/admin/ai/kill-switch/release-requests/${ids.next()}/approve", token = approverToken),
                404,
                "RESOURCE_NOT_FOUND",
            )
        }

        @Test
        fun `kill switch release rejects pending, unknown, mismatched scope, agent, reason, consumed and revoked approvals`() {
            val agentA = UUID.fromString(agentId(register(AgentTestProperties.provisionedUser(), until = start + Duration.ofHours(2))))
            val agentB = UUID.fromString(agentId(register(AgentTestProperties.provisionedUser(), until = start + Duration.ofHours(2))))
            send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"INCIDENT"}""")
            send("PUT", "/api/v1/admin/ai/agents/$agentA/kill-switch", """{"engaged":true,"reasonCode":"ABUSE_REPORT"}""")
            send("PUT", "/api/v1/admin/ai/agents/$agentB/kill-switch", """{"engaged":true,"reasonCode":"POLICY_VIOLATION"}""")

            val pendingRef = requestGlobalApproval("INCIDENT_RESOLVED")
            val secondGlobalRef = requestGlobalApproval("INCIDENT_RESOLVED")
            assertProblem(releaseGlobal("INCIDENT_RESOLVED", pendingRef), 409, "KILL_SWITCH_APPROVAL_INVALID")
            assertProblem(releaseGlobal("INCIDENT_RESOLVED", ids.next().toString()), 409, "KILL_SWITCH_APPROVAL_INVALID")

            approve(pendingRef)
            approve(secondGlobalRef)
            assertProblem(approve(pendingRef), 409, "KILL_SWITCH_APPROVAL_INVALID")
            assertProblem(releaseGlobal("FALSE_POSITIVE", pendingRef), 409, "KILL_SWITCH_APPROVAL_INVALID")
            assertProblem(releaseAgent(agentA, "INCIDENT_RESOLVED", pendingRef), 409, "KILL_SWITCH_APPROVAL_INVALID")

            val agentARef =
                json(
                    send("POST", "/api/v1/admin/ai/agents/$agentA/kill-switch/release-requests", """{"reasonCode":"FALSE_POSITIVE"}"""),
                )["approvalRef"].asString()
            approve(agentARef)
            assertProblem(releaseGlobal("FALSE_POSITIVE", agentARef), 409, "KILL_SWITCH_APPROVAL_INVALID")
            assertProblem(releaseAgent(agentB, "FALSE_POSITIVE", agentARef), 409, "KILL_SWITCH_APPROVAL_INVALID")

            // Consume pendingRef -> re-engage increments generation and REVOKES open secondGlobalRef.
            assertThat(releaseGlobal("INCIDENT_RESOLVED", pendingRef).statusCode()).isEqualTo(200)
            send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reasonCode":"EMERGENCY_MAINTENANCE"}""")
            val revokedStatus =
                db
                    .sql("SELECT status FROM ai_kill_switch_release_approval WHERE id = :id")
                    .param("id", UUID.fromString(secondGlobalRef))
                    .query(String::class.java)
                    .single()
            assertThat(revokedStatus).isEqualTo("REVOKED")

            // Consumed and revoked/stale-generation approvals both fail on the new generation.
            assertProblem(releaseGlobal("INCIDENT_RESOLVED", pendingRef), 409, "KILL_SWITCH_APPROVAL_INVALID")
            assertProblem(releaseGlobal("INCIDENT_RESOLVED", secondGlobalRef), 409, "KILL_SWITCH_APPROVAL_INVALID")
        }

        private fun requestGlobalApproval(reasonCode: String): String =
            json(send("POST", "/api/v1/admin/ai/kill-switch/release-requests", """{"reasonCode":"$reasonCode"}"""))["approvalRef"]
                .asString()

        private fun approve(approvalRef: String): HttpResponse<String> =
            send("POST", "/api/v1/admin/ai/kill-switch/release-requests/$approvalRef/approve", token = approverToken)

        private fun releaseGlobal(
            reasonCode: String,
            approvalRef: String,
        ): HttpResponse<String> =
            send(
                "PUT",
                "/api/v1/admin/ai/kill-switch",
                """{"engaged":false,"reasonCode":"$reasonCode","approvalRef":"$approvalRef"}""",
                token = releaserToken,
            )

        private fun releaseAgent(
            agentId: UUID,
            reasonCode: String,
            approvalRef: String,
        ): HttpResponse<String> =
            send(
                "PUT",
                "/api/v1/admin/ai/agents/$agentId/kill-switch",
                """{"engaged":false,"reasonCode":"$reasonCode","approvalRef":"$approvalRef"}""",
                token = releaserToken,
            )

        @Test
        fun `task deadlines and stopped agents block new tasks`() {
            val agentId = UUID.fromString(agentId(register(AgentTestProperties.provisionedUser(), until = start + Duration.ofDays(1))))
            val task = tasks.open(agentId, "ai-agent.action")
            clock.advance(Duration.ofMinutes(5))
            assertProblem(permit(task.id, "ai-agent.action"), 409, "AI_TASK_NOT_PERMITTED")
            killSwitches.engageAgent(agentId, "INCIDENT", AuditContext(admin))
            val refused = runCatching { tasks.open(agentId, "ai-agent.action") }.exceptionOrNull()
            assertThat(refused).hasMessage("AI_TASK_NOT_PERMITTED")
            assertThat(runCatching { tasks.open(ids.next(), "x") }.exceptionOrNull()).hasMessage("RESOURCE_NOT_FOUND")
        }

        @Test
        fun `admin paths need an ADMIN user token with MFA and scope, the permit needs the gateway`() {
            val path = "/api/v1/admin/ai/kill-switch"
            assertProblem(send("GET", path, token = null), 401, "AUTH_UNAUTHENTICATED")
            val noMfa = TestIssuer.user(admin, "ai.agent:admin", "ai-agent-service", roles = listOf("ADMIN"), mfa = false)
            assertProblem(send("PUT", path, """{"engaged":true,"reasonCode":"INCIDENT"}""", noMfa), 403, "AUTH_MFA_REQUIRED")
            val user = TestIssuer.user(admin, "ai.agent:admin", "ai-agent-service")
            assertProblem(send("PUT", path, """{"engaged":true,"reasonCode":"INCIDENT"}""", user), 403, "AUTH_FORBIDDEN")
            val noScope = TestIssuer.user(admin, "other", "ai-agent-service", roles = listOf("ADMIN"))
            assertProblem(send("GET", path, token = noScope), 403, "AUTH_INSUFFICIENT_SCOPE")
            val service = TestIssuer.service("svc-ai-gateway", "ai.agent:admin", "ai-agent-service")
            assertProblem(send("GET", path, token = service), 403, "AUTH_FORBIDDEN")
            assertThat(json(send("GET", path))["engaged"].asBoolean()).isFalse()

            val permitPath = "/api/v1/internal/ai/tasks/${ids.next()}/inference-permit?featureKey=x"
            val other = TestIssuer.service("social-service", "ai.task:read", "ai-agent-service")
            assertProblem(send("GET", permitPath, token = other), 403, "AUTH_FORBIDDEN")
            assertProblem(send("GET", permitPath, token = adminToken), 403, "AUTH_INSUFFICIENT_SCOPE")
            assertProblem(send("GET", "/api/v1/unknown", token = gatewayToken), 403, "AUTH_FORBIDDEN")
        }

        private fun register(
            user: UUID,
            from: Instant = start,
            until: Instant,
        ) = send(
            "POST",
            "/api/v1/admin/ai/agents",
            """{"userId":"$user","configVersion":1,"activeFrom":"$from","activeUntil":"$until"}""",
        )

        private fun extend(
            agentId: String,
            version: Int,
            until: Instant,
        ) = send(
            "PUT",
            "/api/v1/admin/ai/agents/$agentId/activity-period",
            """{"configVersion":$version,"activeUntil":"$until"}""",
        )

        private fun permit(
            task: UUID,
            feature: String,
        ) = send("GET", "/api/v1/internal/ai/tasks/$task/inference-permit?featureKey=$feature", token = gatewayToken)

        private fun agentId(response: HttpResponse<String>) = json(response)["agentId"].asString()

        private fun events(agentId: String): List<Pair<String, String>> =
            db
                .sql("SELECT event_type, payload FROM ai_agent_outbox WHERE partition_key = :id ORDER BY sequence_number")
                .param("id", UUID.fromString(agentId))
                .query { row, _ -> row.getString("event_type") to row.getString("payload") }
                .list()

        private fun send(
            method: String,
            path: String,
            body: String? = null,
            token: String? = adminToken,
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port$path"))
                    .header("Content-Type", "application/json")
                    .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            token?.let { request.header("Authorization", "Bearer $it") }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body())

        private fun assertProblem(
            response: HttpResponse<String>,
            status: Int,
            code: String,
        ) {
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(status)
            assertThat(response.headers().firstValue("Content-Type").get()).startsWith("application/problem+json")
            assertThat(json(response)["code"].asString()).isEqualTo(code)
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = AgentTestProperties.register(registry)
        }
    }
