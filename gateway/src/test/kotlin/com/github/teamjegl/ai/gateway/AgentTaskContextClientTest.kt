package com.github.teamjegl.ai.gateway

import com.github.teamjegl.ai.gateway.provider.MockProvider
import com.github.teamjegl.ai.gateway.provider.ProviderOutcome
import com.github.teamjegl.ai.gateway.provider.ProviderRequest
import com.github.teamjegl.ai.gateway.task.AgentTaskContextClient
import com.github.teamjegl.ai.gateway.task.TaskDecision
import com.github.teamjegl.ai.shared.Caller
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.TokenKind
import com.github.teamjegl.common.core.UuidV7Generator
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant

class AgentTaskContextClientTest {
    private val ids = UuidV7Generator()
    private val task = ids.next()
    private val agent = ids.next()
    private val caller = Caller(TokenKind.SERVICE, "ai-agent-service", "ai-agent-service")

    @Volatile private var status = 200

    @Volatile private var body = ""

    @Volatile private var seenAuthorization: String? = null

    @Volatile private var seenQuery: String? = null
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                seenAuthorization = exchange.requestHeaders.getFirst("Authorization")
                seenQuery = exchange.requestURI.rawQuery
                val bytes = body.toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            start()
        }

    @AfterEach
    fun stop() = server.stop(0)

    private fun client(
        url: String = "http://127.0.0.1:${server.address.port}",
        tokens: ServiceTokenProvider = ServiceTokenProvider { "test-token-$it" },
    ) = AgentTaskContextClient(
        GatewayProperties(
            GatewayProperties.Security(issuer = "http://issuer.invalid"),
            agent = GatewayProperties.Agent(baseUrl = url),
        ),
        tokens,
    )

    @Test
    fun `a permit allows the task with the agent, deadline and fence metadata`() {
        body =
            """
            {
              "taskId": "$task",
              "agentId": "$agent",
              "featureKey": "ai-agent.action",
              "deadline": "2026-12-14T00:05:00Z",
              "activeUntil": "2026-12-14T01:00:00Z",
              "permitExpiresAt": "2026-12-14T00:00:20Z",
              "agentVersion": 7,
              "agentKillSwitchGeneration": 2,
              "globalKillSwitchGeneration": 5
            }
            """.trimIndent()
        val decision = client().resolve(caller, task, "ai-agent.action")
        assertThat(decision).isInstanceOf(TaskDecision.Allowed::class.java)
        val context = (decision as TaskDecision.Allowed).context
        assertThat(context.agentId).isEqualTo(agent)
        assertThat(context.deadline).isEqualTo(Instant.parse("2026-12-14T00:05:00Z"))
        assertThat(context.activeUntil).isEqualTo(Instant.parse("2026-12-14T01:00:00Z"))
        assertThat(context.permitExpiresAt).isEqualTo(Instant.parse("2026-12-14T00:00:20Z"))
        assertThat(context.agentVersion).isEqualTo(7L)
        assertThat(context.agentKillSwitchGeneration).isEqualTo(2L)
        assertThat(context.globalKillSwitchGeneration).isEqualTo(5L)
        assertThat(seenAuthorization).isEqualTo("Bearer test-token-ai-agent-service")
        assertThat(seenQuery).isEqualTo("featureKey=ai-agent.action")
    }

    @Test
    fun `missing, null, or malformed permit fence fields fail closed`() {
        val valid =
            mapOf(
                "taskId" to "\"$task\"",
                "agentId" to "\"$agent\"",
                "featureKey" to "\"ai-agent.action\"",
                "deadline" to "\"2026-12-14T00:05:00Z\"",
                "activeUntil" to "\"2026-12-14T01:00:00Z\"",
                "permitExpiresAt" to "\"2026-12-14T00:00:20Z\"",
                "agentVersion" to "7",
                "agentKillSwitchGeneration" to "2",
                "globalKillSwitchGeneration" to "5",
            )

        fun json(entries: Map<String, String>) = entries.entries.joinToString(",", "{", "}") { (k, v) -> "\"$k\":$v" }

        val requiredFields =
            listOf(
                "deadline",
                "activeUntil",
                "permitExpiresAt",
                "agentVersion",
                "agentKillSwitchGeneration",
                "globalKillSwitchGeneration",
            )
        val invalidBodies =
            buildList {
                requiredFields.forEach { field ->
                    add(json(valid - field))
                    add(json(valid + (field to "null")))
                }
                add(json(valid + ("deadline" to "\"not-an-instant\"")))
                add(json(valid + ("deadline" to "123")))
                add(json(valid + ("activeUntil" to "\"bad\"")))
                add(json(valid + ("activeUntil" to "123")))
                add(json(valid + ("permitExpiresAt" to "\"bad\"")))
                add(json(valid + ("permitExpiresAt" to "123")))
                add(json(valid + ("agentVersion" to "\"3\"")))
                add(json(valid + ("agentVersion" to "1.5")))
                add(json(valid + ("agentVersion" to "true")))
                add(json(valid + ("agentVersion" to "0")))
                add(json(valid + ("agentVersion" to "-1")))
                add(json(valid + ("agentKillSwitchGeneration" to "\"x\"")))
                add(json(valid + ("agentKillSwitchGeneration" to "-1")))
                add(json(valid + ("globalKillSwitchGeneration" to "2.5")))
                add(json(valid + ("globalKillSwitchGeneration" to "-1")))
                add("[]")
            }
        invalidBodies.forEach { bad ->
            body = bad
            assertThat(client().resolve(caller, task, "ai-agent.action"))
                .describedAs("body=%s", bad)
                .isEqualTo(TaskDecision.Unavailable)
        }
    }

    private fun permitBody(
        deadline: String,
        activeUntil: String,
        permitExpiresAt: String,
    ) = """
        {
          "taskId": "$task",
          "agentId": "$agent",
          "featureKey": "ai-agent.action",
          "deadline": "$deadline",
          "activeUntil": "$activeUntil",
          "permitExpiresAt": "$permitExpiresAt",
          "agentVersion": 7,
          "agentKillSwitchGeneration": 2,
          "globalKillSwitchGeneration": 5
        }
        """.trimIndent()

    @Test
    fun `permitExpiresAt after deadline or activeUntil fails closed`() {
        val outOfBounds =
            listOf(
                Triple("2026-12-14T00:05:00Z", "2026-12-14T01:00:00Z", "2026-12-14T00:05:01Z"),
                Triple("2026-12-14T01:00:00Z", "2026-12-14T00:05:00Z", "2026-12-14T00:05:01Z"),
                Triple("2026-12-14T00:05:00Z", "2026-12-14T00:10:00Z", "2026-12-14T00:10:01Z"),
            )
        outOfBounds.forEach { (deadline, activeUntil, permitExpiresAt) ->
            body = permitBody(deadline = deadline, activeUntil = activeUntil, permitExpiresAt = permitExpiresAt)
            assertThat(client().resolve(caller, task, "ai-agent.action"))
                .describedAs("deadline=%s activeUntil=%s permitExpiresAt=%s", deadline, activeUntil, permitExpiresAt)
                .isEqualTo(TaskDecision.Unavailable)
        }
    }

    @Test
    fun `permitExpiresAt equal to deadline or activeUntil is allowed when within both bounds`() {
        val boundaryCases =
            listOf(
                Triple("2026-12-14T00:05:00Z", "2026-12-14T01:00:00Z", "2026-12-14T00:05:00Z"),
                Triple("2026-12-14T00:05:00Z", "2026-12-14T00:05:00Z", "2026-12-14T00:05:00Z"),
                Triple("2026-12-14T01:00:00Z", "2026-12-14T00:05:00Z", "2026-12-14T00:05:00Z"),
            )
        boundaryCases.forEach { (deadline, activeUntil, permitExpiresAt) ->
            body = permitBody(deadline = deadline, activeUntil = activeUntil, permitExpiresAt = permitExpiresAt)
            val decision = client().resolve(caller, task, "ai-agent.action")
            assertThat(decision)
                .describedAs("deadline=%s activeUntil=%s permitExpiresAt=%s", deadline, activeUntil, permitExpiresAt)
                .isInstanceOf(TaskDecision.Allowed::class.java)
            val context = (decision as TaskDecision.Allowed).context
            assertThat(context.deadline).isEqualTo(Instant.parse(deadline))
            assertThat(context.activeUntil).isEqualTo(Instant.parse(activeUntil))
            assertThat(context.permitExpiresAt).isEqualTo(Instant.parse(permitExpiresAt))
        }
    }

    @Test
    fun `a permit for another task or feature is not trusted`() {
        val fence =
            """
            "deadline":"2026-12-14T00:05:00Z",
            "activeUntil":"2026-12-14T01:00:00Z",
            "permitExpiresAt":"2026-12-14T00:00:20Z",
            "agentVersion":1,
            "agentKillSwitchGeneration":0,
            "globalKillSwitchGeneration":0
            """.trimIndent().replace("\n", "")
        body = """{"taskId":"${ids.next()}","agentId":"$agent","featureKey":"ai-agent.action",$fence}"""
        assertThat(client().resolve(caller, task, "ai-agent.action")).isEqualTo(TaskDecision.Unavailable)
        body = """{"taskId":"$task","agentId":"$agent","featureKey":"other",$fence}"""
        assertThat(client().resolve(caller, task, "ai-agent.action")).isEqualTo(TaskDecision.Unavailable)
    }

    @Test
    fun `maxPermitTtl enforces a positive ceiling of at most 5 seconds`() {
        assertThat(GatewayProperties.Inference().maxPermitTtl).isEqualTo(Duration.ofSeconds(5))
        assertThat(GatewayProperties.Inference(maxPermitTtl = Duration.ofSeconds(2)).maxPermitTtl)
            .isEqualTo(Duration.ofSeconds(2))
        assertThatIllegalArgumentException().isThrownBy {
            GatewayProperties.Inference(maxPermitTtl = Duration.ZERO)
        }
        assertThatIllegalArgumentException().isThrownBy {
            GatewayProperties.Inference(maxPermitTtl = Duration.ofSeconds(6))
        }
    }

    @Test
    fun `refusals deny and outages fail closed`() {
        status = 409
        assertThat(client().resolve(caller, task, "f")).isInstanceOf(TaskDecision.Denied::class.java)
        status = 404
        assertThat(client().resolve(caller, task, "f")).isInstanceOf(TaskDecision.Denied::class.java)
        status = 500
        assertThat(client().resolve(caller, task, "f")).isEqualTo(TaskDecision.Unavailable)
        status = 401
        assertThat(client().resolve(caller, task, "f")).isEqualTo(TaskDecision.Unavailable)
        assertThat(client(url = "http://127.0.0.1:1").resolve(caller, task, "f")).isEqualTo(TaskDecision.Unavailable)
        assertThat(client(tokens = ServiceTokenProvider.UNCONFIGURED).resolve(caller, task, "f"))
            .isEqualTo(TaskDecision.Unavailable)
    }

    @Test
    fun `unregistered callers are denied without calling the agent`() {
        val other = Caller(TokenKind.SERVICE, "social-service", "social-service")
        assertThat(client().resolve(other, task, "f")).isEqualTo(TaskDecision.Denied("CALLER_NOT_REGISTERED"))
        assertThat(seenAuthorization).isNull()
    }

    @Test
    fun `mock provider returns the fixed fixture for any input`() {
        val provider = MockProvider()
        val deadline = Instant.now().plusSeconds(1)
        val a = provider.infer(ProviderRequest("mock:fixture-v1", "a", 10, deadline))
        val b = provider.infer(ProviderRequest("mock:fixture-v1", "completely different", 10, deadline))
        assertThat(a).isEqualTo(b)
        assertThat((a as ProviderOutcome.Completed).output).isEqualTo("Mock inference completed.")
        assertThat(provider.supports("paid:model")).isFalse()
        assertThatIllegalArgumentException().isThrownBy {
            provider.infer(ProviderRequest("paid:model", "a", 10, deadline))
        }
    }
}
