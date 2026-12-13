package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.event.AgentEvents
import com.github.teamjegl.ai.agent.lifecycle.AgentService
import com.github.teamjegl.ai.agent.task.TaskService
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestIssuer
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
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
        private val tasks: TaskService,
        private val clock: TestClock,
        private val db: JdbcClient,
        private val mapper: ObjectMapper,
        @LocalServerPort private val port: Int,
    ) {
        private val ids = UuidV7Generator()
        private val http = HttpClient.newHttpClient()
        private val admin = ids.next()
        private val adminToken = TestIssuer.user(admin, "ai.agent:admin", "ai-agent-service", roles = listOf("ADMIN"))
        private val gatewayToken = TestIssuer.service("ai-gateway", "ai.task:read", "ai-agent-service")
        private val start = Instant.parse("2026-12-14T00:00:00Z")

        @BeforeEach
        fun reset() {
            clock.now = start.plusSeconds(10)
        }

        @AfterEach
        fun releaseGlobalSwitch() {
            send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":false}""")
        }

        @Test
        fun `registration creates an active agent with version 1 and a created event`() {
            val user = ids.next()
            val created = register(user, until = start + Duration.ofDays(1))
            assertThat(created.statusCode()).isEqualTo(201)
            val body = json(created)
            assertThat(body["status"].asString()).isEqualTo("ACTIVE")
            assertThat(body["version"].asLong()).isEqualTo(1)
            assertThat(body["killSwitch"]["engaged"].asBoolean()).isFalse()
            val agentId = body["agentId"].asString()
            assertThat(json(send("GET", "/api/v1/admin/ai/agents/$agentId"))).isEqualTo(body)

            val events = events(agentId)
            assertThat(events.map { it.first }).containsExactly(AgentEvents.CREATED)
            assertThat(EventContract.errors(AgentEvents.CREATED, events[0].second)).isEmpty()
            assertThat(mapper.readTree(events[0].second)["data"]["version"].asLong()).isEqualTo(1)

            assertProblem(register(user, until = start + Duration.ofDays(1)), 409, "AI_AGENT_ALREADY_EXISTS")
            assertProblem(register(ids.next(), from = start - Duration.ofHours(1), until = start), 409, "AI_AGENT_PERIOD_ENDED")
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
            val reversed = register(ids.next(), from = start, until = start.minusSeconds(1))
            assertProblem(reversed, 400, "VALIDATION_FAILED")
            assertProblem(send("POST", "/api/v1/admin/ai/agents", "[]"), 400, "VALIDATION_FAILED")
            assertProblem(send("POST", "/api/v1/admin/ai/agents", "{"), 400, "VALIDATION_FAILED")
        }

        @Test
        fun `expiry moves the agent offline once and an approved extension reactivates it`() {
            val agentId = agentId(register(ids.next(), until = start + Duration.ofHours(1)))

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
            val agentId = agentId(register(ids.next(), until = start + Duration.ofHours(1)))
            clock.now = start + Duration.ofHours(3)
            agents.expireDue()
            val later = json(extend(agentId, 2, start + Duration.ofHours(2)))
            assertThat(later["status"].asString()).isEqualTo("OFFLINE")
            assertThat(later["version"].asLong()).isEqualTo(2)
            assertThat(events(agentId)).hasSize(2)
        }

        @Test
        fun `inference permit checks the task, agent period and kill switches at call time`() {
            val agentId = UUID.fromString(agentId(register(ids.next(), until = start + Duration.ofHours(1))))
            val task = tasks.open(agentId, "ai-agent.action")
            val permit = permit(task.id, "ai-agent.action")
            assertThat(permit.statusCode()).isEqualTo(200)
            assertThat(json(permit)["agentId"].asString()).isEqualTo(agentId.toString())
            assertThat(json(permit)["deadline"].asString()).isEqualTo(task.deadline.toString())
            assertProblem(permit(task.id, "other.feature"), 409, "AI_TASK_NOT_PERMITTED")
            assertProblem(permit(ids.next(), "ai-agent.action"), 404, "RESOURCE_NOT_FOUND")

            val killed = send("PUT", "/api/v1/admin/ai/agents/$agentId/kill-switch", """{"engaged":true,"reason":"abuse report"}""")
            assertThat(json(killed)["killSwitch"]["engaged"].asBoolean()).isTrue()
            assertThat(json(killed)["killSwitch"]["reason"].asString()).isEqualTo("abuse report")
            assertProblem(permit(task.id, "ai-agent.action"), 409, "AI_TASK_NOT_PERMITTED")
            send("PUT", "/api/v1/admin/ai/agents/$agentId/kill-switch", """{"engaged":false,"reason":null}""")
            assertThat(permit(task.id, "ai-agent.action").statusCode()).isEqualTo(200)

            val global = send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":true,"reason":"incident"}""")
            assertThat(json(global)["engaged"].asBoolean()).isTrue()
            assertThat(json(send("GET", "/api/v1/admin/ai/kill-switch"))["reason"].asString()).isEqualTo("incident")
            assertProblem(permit(task.id, "ai-agent.action"), 409, "AI_TASK_NOT_PERMITTED")
            send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":false}""")
            assertThat(permit(task.id, "ai-agent.action").statusCode()).isEqualTo(200)

            clock.now = start + Duration.ofHours(1)
            // The period check does not wait for the expiry job.
            assertProblem(permit(task.id, "ai-agent.action"), 409, "AI_TASK_NOT_PERMITTED")
            assertProblem(
                send("PUT", "/api/v1/admin/ai/agents/${ids.next()}/kill-switch", """{"engaged":true}"""),
                404,
                "RESOURCE_NOT_FOUND",
            )
            assertProblem(send("PUT", "/api/v1/admin/ai/kill-switch", """{"engaged":"yes"}"""), 400, "VALIDATION_FAILED")
        }

        @Test
        fun `task deadlines and stopped agents block new tasks`() {
            val agentId = UUID.fromString(agentId(register(ids.next(), until = start + Duration.ofDays(1))))
            val task = tasks.open(agentId, "ai-agent.action")
            clock.advance(Duration.ofMinutes(5))
            assertProblem(permit(task.id, "ai-agent.action"), 409, "AI_TASK_NOT_PERMITTED")
            agents.setKillSwitch(agentId, true, "stop", admin)
            val refused = runCatching { tasks.open(agentId, "ai-agent.action") }.exceptionOrNull()
            assertThat(refused).hasMessage("AI_TASK_NOT_PERMITTED")
            assertThat(runCatching { tasks.open(ids.next(), "x") }.exceptionOrNull()).hasMessage("RESOURCE_NOT_FOUND")
        }

        @Test
        fun `admin paths need an ADMIN user token with MFA and scope, the permit needs the gateway`() {
            val path = "/api/v1/admin/ai/kill-switch"
            assertProblem(send("GET", path, token = null), 401, "AUTH_UNAUTHENTICATED")
            val noMfa = TestIssuer.user(admin, "ai.agent:admin", "ai-agent-service", roles = listOf("ADMIN"), mfa = false)
            assertProblem(send("PUT", path, """{"engaged":true}""", noMfa), 403, "AUTH_MFA_REQUIRED")
            val user = TestIssuer.user(admin, "ai.agent:admin", "ai-agent-service")
            assertProblem(send("PUT", path, """{"engaged":true}""", user), 403, "AUTH_FORBIDDEN")
            val noScope = TestIssuer.user(admin, "other", "ai-agent-service", roles = listOf("ADMIN"))
            assertProblem(send("GET", path, token = noScope), 403, "AUTH_INSUFFICIENT_SCOPE")
            val service = TestIssuer.service("ai-gateway", "ai.agent:admin", "ai-agent-service")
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
