package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.gateway.GatewayInferenceClient
import com.github.teamjegl.ai.agent.gateway.InferenceCall
import com.github.teamjegl.ai.agent.gateway.InferenceResult
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.common.core.UuidV7Generator
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

class GatewayInferenceClientTest {
    private val ids = UuidV7Generator()
    private val clock = TestClock()
    private val waits = mutableListOf<Duration>()
    private val requests = ConcurrentLinkedQueue<Pair<String?, String>>()
    private val replies = ConcurrentLinkedQueue<Reply>()

    private data class Reply(
        val status: Int,
        val body: String = "",
        val retryAfter: String? = null,
        val drop: Boolean = false,
        /** Sends the headers and part of the body, then stops sending for [STALL]. */
        val stall: Boolean = false,
    )

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newVirtualThreadPerTaskExecutor()
            createContext("/api/v1/internal/ai/inferences") { exchange ->
                requests += exchange.requestHeaders.getFirst("Idempotency-Key") to
                    exchange.requestBody.readAllBytes().decodeToString()
                val reply = replies.poll() ?: Reply(500)
                if (reply.drop) {
                    exchange.close()
                    return@createContext
                }
                reply.retryAfter?.let { exchange.responseHeaders.set("Retry-After", it) }
                exchange.responseHeaders.set("Content-Type", "application/json")
                val bytes = reply.body.toByteArray()
                if (reply.stall) {
                    exchange.sendResponseHeaders(reply.status, 0)
                    runCatching {
                        exchange.responseBody.write(bytes, 0, bytes.size / 2)
                        exchange.responseBody.flush()
                        Thread.sleep(STALL.toMillis())
                    }
                    exchange.close()
                    return@createContext
                }
                exchange.sendResponseHeaders(reply.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            start()
        }

    @AfterEach
    fun stop() = server.stop(0)

    private fun client(
        tokens: ServiceTokenProvider = ServiceTokenProvider { "test" },
        timeout: Duration = Duration.ofSeconds(15),
        maxResponseBytes: Int = 256 * 1024,
    ) = GatewayInferenceClient(
        AgentProperties(
            AgentProperties.Security(issuer = "http://issuer.invalid"),
            gateway =
                AgentProperties.Gateway(
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                    timeout = timeout,
                    maxResponseBytes = maxResponseBytes,
                ),
        ),
        tokens,
        clock,
        JsonMapper.builder().build(),
    ) {
        waits += it
        clock.advance(it)
    }

    private fun call(deadline: Duration = Duration.ofMinutes(1)) =
        InferenceCall(ids.next(), "ai-agent.action", "mock:fixture-v1", "input", ids.next(), clock.instant() + deadline)

    private val success =
        """{"inferenceId":"${ids.next()}","modelId":"mock:fixture-v1","output":"Mock inference completed.",""" +
            """"usage":{"inputTokens":5,"outputTokens":4,"cachedInputTokens":0,"reasoningTokens":0},"cost":{"amountMinor":0}}"""

    @Test
    fun `503 and 504 are retried at most twice with the same key and body`() {
        replies += listOf(Reply(503, retryAfter = "2"), Reply(504), Reply(200, success))
        val call = call()
        val result = client().infer(call)
        assertThat(result).isInstanceOf(InferenceResult.Completed::class.java)
        assertThat((result as InferenceResult.Completed).output).isEqualTo("Mock inference completed.")
        assertThat(requests.map { it.first }.distinct()).containsExactly(call.key.toString())
        assertThat(requests.map { it.second }.distinct()).hasSize(1)
        assertThat(waits).containsExactly(Duration.ofSeconds(2))
    }

    @Test
    fun `stops after three sends and leaves the result unconfirmed`() {
        replies += listOf(Reply(503), Reply(504), Reply(503), Reply(200, success))
        assertThat(client().infer(call())).isEqualTo(InferenceResult.Unconfirmed(503))
        assertThat(requests).hasSize(3)
    }

    @Test
    fun `a lost response is retried`() {
        replies += listOf(Reply(0, drop = true), Reply(200, success))
        assertThat(client().infer(call())).isInstanceOf(InferenceResult.Completed::class.java)
        assertThat(requests).hasSize(2)
    }

    @Test
    fun `no retry when Retry-After would pass the deadline`() {
        replies += listOf(Reply(503, retryAfter = "30"), Reply(200, success))
        assertThat(client().infer(call(deadline = Duration.ofSeconds(20)))).isEqualTo(InferenceResult.Unconfirmed(503))
        assertThat(requests).hasSize(1)
        assertThat(waits).isEmpty()
    }

    @Test
    fun `409 in progress and definite failures are not retried`() {
        replies += Reply(409, """{"code":"IDEMPOTENCY_REQUEST_IN_PROGRESS"}""")
        assertThat(client().infer(call())).isEqualTo(InferenceResult.InProgress)
        replies += Reply(429, """{"code":"RATE_LIMITED"}""", retryAfter = "5")
        assertThat(client().infer(call())).isEqualTo(InferenceResult.Failed(429, "RATE_LIMITED"))
        replies += Reply(409, """{"code":"OTHER_CONFLICT"}""")
        assertThat(client().infer(call())).isEqualTo(InferenceResult.Failed(409, "OTHER_CONFLICT"))
        assertThat(requests).hasSize(3)
    }

    @Test
    fun `an expired deadline or missing service token sends nothing`() {
        assertThat(client().infer(call(deadline = Duration.ZERO))).isEqualTo(InferenceResult.Unconfirmed(null))
        assertThat(client(ServiceTokenProvider.UNCONFIGURED).infer(call()))
            .isEqualTo(InferenceResult.Failed(0, "SERVICE_TOKEN_UNAVAILABLE"))
        assertThat(requests).isEmpty()
    }

    @Test
    fun `a body that stalls is cut off by the send deadline and counts as a lost response`() {
        replies += listOf(Reply(200, success, stall = true), Reply(200, success))
        val started = System.nanoTime()

        val result = client(timeout = Duration.ofMillis(300)).infer(call())

        assertThat(result).isInstanceOf(InferenceResult.Completed::class.java)
        assertThat(requests).hasSize(2)
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(STALL)
    }

    @Test
    fun `a body past the size cap is not parsed`() {
        replies += Reply(200, """{"inferenceId":"${ids.next()}","output":"${"x".repeat(2048)}"}""")
        assertThat(client(maxResponseBytes = 1024).infer(call())).isEqualTo(InferenceResult.Failed(200, "GATEWAY_RESPONSE_TOO_LARGE"))
        // A large error body is not parsed either, and is not retried.
        replies += Reply(500, """{"code":"INTERNAL_ERROR","pad":"${"x".repeat(2048)}"}""")
        assertThat(client(maxResponseBytes = 1024).infer(call())).isEqualTo(InferenceResult.Failed(500, "GATEWAY_RESPONSE_TOO_LARGE"))
        assertThat(requests).hasSize(2)
    }

    @Test
    fun `a 200 answer that fails validation is a failure, not a result`() {
        val invalid =
            listOf(
                """{"output":"Mock inference completed."}""",
                """{"inferenceId":"not-a-uuid","output":"Mock inference completed."}""",
                """{"inferenceId":"${java.util.UUID.randomUUID()}","output":"Mock inference completed."}""",
                """{"inferenceId":"${ids.next()}","output":42}""",
                """{"inferenceId":"${ids.next()}"}""",
                """["not", "an", "object"]""",
                "not json",
                "",
            )
        invalid.forEach { body ->
            replies += Reply(200, body)
            assertThat(client().infer(call())).isEqualTo(InferenceResult.Failed(200, "GATEWAY_RESPONSE_INVALID"))
        }
        // Problem codes outside the fixed pattern are not passed on.
        replies += Reply(400, """{"code":"see https://example.invalid"}""")
        assertThat(client().infer(call())).isEqualTo(InferenceResult.Failed(400, null))
        assertThat(requests).hasSize(invalid.size + 1)
    }

    private companion object {
        val STALL: Duration = Duration.ofSeconds(3)
    }
}
