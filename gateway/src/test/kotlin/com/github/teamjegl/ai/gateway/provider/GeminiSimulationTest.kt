package com.github.teamjegl.ai.gateway.provider

import com.github.teamjegl.ai.gateway.inference.InferenceRequest
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.Executors

class GeminiSimulationTest {
    private val clock = TestClock(Instant.parse("2026-12-30T14:59:59Z"))
    private val alerts = mutableListOf<BudgetAlert>()
    private val request = ProviderRequest(MockProvider.MODEL_ID, "유저", 256, Instant.MAX, "설정", "메모")
    private val prices = GeminiModel.entries.associateWith { TokenPrices(BigDecimal.ONE, BigDecimal("2")) }
    private val simulation = GeminiSimulation(clock, prices, "승인 문장 테스트", alerts::add)

    private fun runFixture(
        purpose: Purpose,
        tokens: Int = 0,
    ) = simulation.infer(purpose, request, 0) { _, _ -> Fixture(TokenUsage(tokens, 0, 0, 0)) }

    private fun concurrent(
        purpose: Purpose,
        tokens: Int = 0,
    ) = Executors.newFixedThreadPool(12).use { pool ->
        List(180) { pool.submit<SimulationResult> { runFixture(purpose, tokens) } }
            .count { it.get() is SimulationResult.Reply }
    }

    @Test
    fun `daily last thirty slots are reserved across callers until KST midnight`() {
        assertThat(concurrent(Purpose.NEWSPAPER)).isEqualTo(120)
        assertThat(runFixture(Purpose.USER_REPLY)).isEqualTo(SimulationResult.Blocked)
        assertThat(concurrent(Purpose.INFO_DESK)).isEqualTo(30)
        clock.now = clock.now.plusSeconds(1)
        assertThat(runFixture(Purpose.USER_REPLY)).isInstanceOf(SimulationResult.Reply::class.java)
    }

    @Test
    fun `monthly crossings are atomic and reset on the first KST day`() {
        assertThat(concurrent(Purpose.INFO_DESK, 100000)).isEqualTo(100)
        assertThat(alerts.map { it.percent }).containsExactly(80, 100)
        clock.now = clock.now.plusSeconds(1)
        assertThat(runFixture(Purpose.INFO_DESK)).isEqualTo(SimulationResult.Blocked)
        clock.now = Instant.parse("2026-12-31T15:00:00Z")
        assertThat(runFixture(Purpose.INFO_DESK, 10000000)).isInstanceOf(SimulationResult.Reply::class.java)
        assertThat(alerts.map { it.percent }).containsExactly(80, 100, 80, 100)
    }

    @Test
    fun `only reactions switch at eight dollars and overspend is denied`() {
        fun models() = Purpose.entries.filter { (runFixture(it) as SimulationResult.Reply).model == GeminiModel.FLASH_LITE_3_5 }
        val lite = listOf(Purpose.MEETING_NOTICE, Purpose.MONOLOGUE, Purpose.SMALL_STORY)
        assertThat(models()).isEqualTo(lite)
        simulation.infer(Purpose.USER_REPLY, request, 0) { _, input ->
            assertThat(input).isEqualTo(request)
            Fixture(TokenUsage(6000000, 1000000, 0, 0))
        }
        assertThat(models()).isEqualTo(listOf(Purpose.RECORD_REACTION) + lite)
        assertThat(runFixture(Purpose.PRAYER_REPLY, 2000001)).isEqualTo(SimulationResult.Blocked)
        assertThat(runFixture(Purpose.PRAYER_REPLY, 2000000)).isInstanceOf(SimulationResult.Reply::class.java)
    }

    @Test
    fun `retry only transient errors and stop before a third AI reply`() {
        SimulatedFailure.entries.forEach { failure ->
            var attempts = 0
            val result =
                simulation.infer(Purpose.USER_REPLY, request, 1) { _, _ ->
                    attempts++
                    Fixture(MockProvider.USAGE, failure, "unsafe")
                }
            assertThat(attempts).isEqualTo(if (failure == SimulatedFailure.BUSY || failure == SimulatedFailure.TIMEOUT) 2 else 1)
            assertThat(result).isEqualTo(SimulationResult.Reply("승인 문장 테스트", GeminiModel.FLASH_3_8, true))
        }
        assertThat(simulation.infer(Purpose.USER_REPLY, request, 2) { _, _ -> error("third reply") })
            .isEqualTo(SimulationResult.Blocked)
    }

    @Test
    fun `retry consumes the last general slot and can recover`() {
        repeat(118) { runFixture(Purpose.USER_REPLY) }
        var first = true
        val reply =
            simulation.infer(Purpose.USER_REPLY, request, 0) { _, _ ->
                val failure = if (first) SimulatedFailure.TIMEOUT else null
                first = false
                Fixture(MockProvider.USAGE, failure)
            }
        assertThat(reply).isEqualTo(SimulationResult.Reply(MockProvider.OUTPUT, GeminiModel.FLASH_3_8, false))
        assertThat(runFixture(Purpose.USER_REPLY)).isEqualTo(SimulationResult.Blocked)
    }

    @Test
    fun `gateway counts code points and hashes each prompt channel`() {
        val body =
            JsonMapper
                .builder()
                .build()
                .createObjectNode()
                .put("taskId", UuidV7Generator().next().toString())
                .put("featureKey", "info-desk.reply")
                .put("modelId", MockProvider.MODEL_ID)
                .put("input", "🌱".repeat(8000))
        val original = InferenceRequest.parse(body)
        val configured = InferenceRequest.parse(body.put("systemInstruction", "설정"))
        assertThat(configured.hash()).isNotEqualTo(original.hash())
        assertThat(InferenceRequest.parse(body.put("userContext", "메모")).hash()).isNotEqualTo(configured.hash())
        assertThatThrownBy { InferenceRequest.parse(body.put("input", original.input + "가")) }
            .isInstanceOf(ProblemException::class.java)
    }
}
