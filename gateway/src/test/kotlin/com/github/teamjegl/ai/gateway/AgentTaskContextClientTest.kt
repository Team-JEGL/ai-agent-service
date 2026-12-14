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
    fun `optional permit fields default to null and malformed fields fail closed`() {
        body = """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","deadline":null}"""
        val minimal = (client().resolve(caller, task, "ai-agent.action") as TaskDecision.Allowed).context
        assertThat(minimal.deadline).isNull()
        assertThat(minimal.activeUntil).isNull()
        assertThat(minimal.permitExpiresAt).isNull()
        assertThat(minimal.agentVersion).isNull()
        assertThat(minimal.agentKillSwitchGeneration).isNull()
        assertThat(minimal.globalKillSwitchGeneration).isNull()

        val malformedBodies =
            listOf(
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","deadline":"not-an-instant"}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","deadline":123}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","activeUntil":"bad"}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","activeUntil":123}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","permitExpiresAt":"bad"}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","agentVersion":"3"}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","agentVersion":1.5}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","agentVersion":true}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","agentKillSwitchGeneration":"x"}""",
                """{"taskId":"$task","agentId":"$agent","featureKey":"ai-agent.action","globalKillSwitchGeneration":2.5}""",
                """[]""",
            )
        malformedBodies.forEach { bad ->
            body = bad
            assertThat(client().resolve(caller, task, "ai-agent.action"))
                .describedAs("body=%s", bad)
                .isEqualTo(TaskDecision.Unavailable)
        }
    }

    @Test
    fun `a permit for another task or feature is not trusted`() {
        body = """{"taskId":"${ids.next()}","agentId":"$agent","featureKey":"ai-agent.action","deadline":null}"""
        assertThat(client().resolve(caller, task, "ai-agent.action")).isEqualTo(TaskDecision.Unavailable)
        body = """{"taskId":"$task","agentId":"$agent","featureKey":"other","deadline":null}"""
        assertThat(client().resolve(caller, task, "ai-agent.action")).isEqualTo(TaskDecision.Unavailable)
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
