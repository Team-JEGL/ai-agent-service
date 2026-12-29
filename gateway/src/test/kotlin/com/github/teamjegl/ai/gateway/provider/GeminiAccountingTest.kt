package com.github.teamjegl.ai.gateway.provider

import com.github.teamjegl.ai.shared.TestClock
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

class GeminiAccountingTest {
    private val request = ProviderRequest(MockProvider.MODEL_ID, "유저", 256, Instant.MAX)
    private val rates = TokenPrices(BigDecimal.ONE, BigDecimal("2"))
    private val alerts = mutableListOf<BudgetAlert>()
    private val simulation = GeminiSimulation(TestClock(), GeminiModel.entries.associateWith { rates }, "대체문", alerts::add)

    @Test
    fun `five million reasoning tokens reserve and settle exactly ten dollars`() {
        val reasoning = TokenUsage(0, 0, 0, 5000000)
        val reply =
            simulation.infer(Purpose.USER_REPLY, request, 0, reasoning) { _, _ ->
                assertThat(simulation.infer(Purpose.INFO_DESK, request, 0, MockProvider.USAGE) { _, _ -> error("overbooked") })
                    .isEqualTo(SimulationResult.Blocked)
                Fixture(reasoning)
            }
        assertThat(reply).isInstanceOf(SimulationResult.Reply::class.java)
        assertThat(alerts.map { it.percent }).containsExactly(80, 100)
        assertBlocked()
    }

    @Test
    fun `count output and separate reasoning once without overflowing an Int`() {
        assertThat(rates.estimate(TokenUsage(1000000, 1000000, 1000000, 500000))).isEqualByComparingTo("4")
        assertThat(rates.estimate(TokenUsage(0, Int.MAX_VALUE, 0, 1))).isEqualByComparingTo("4294.967296")
        assertThatThrownBy { rates.estimate(TokenUsage(0, 0, 0, -1)) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `one dollar actual against a millidollar reservation is fully charged before each error`() {
        repeat(10) { index ->
            assertThatThrownBy {
                simulation.infer(Purpose.USER_REPLY, request, 0, TokenUsage(1000, 0, 0, 0)) { _, _ ->
                    Fixture(TokenUsage(1000000, 0, 0, 0))
                }
            }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("cost bound")
            val expected = listOf(80, 100).filter { it <= (index + 1) * 10 }
            assertThat(alerts.map { it.percent }).isEqualTo(expected)
        }
        assertBlocked()
    }

    @Test
    fun `warning failure cannot suppress the reply or the cap alert`() {
        val service =
            GeminiSimulation(TestClock(), GeminiModel.entries.associateWith { rates }, "대체문") {
                alerts.add(it)
                if (it.percent == 80) error("simulated notification failure")
            }
        val usage = TokenUsage(10000000, 0, 0, 0)
        val result = service.infer(Purpose.USER_REPLY, request, 0, usage) { _, _ -> Fixture(usage) }
        assertThat(result).isEqualTo(SimulationResult.Reply(MockProvider.OUTPUT, GeminiModel.FLASH_3_8, false))
        assertThat(alerts.map { it.percent }).containsExactly(80, 100)
        assertThat(service.alertFailureCount).isEqualTo(1L)
        assertBlocked(service)
    }

    @Test
    fun `overrun across both thresholds remains the reported error when both alerts fail`() {
        val service =
            GeminiSimulation(TestClock(), GeminiModel.entries.associateWith { rates }, "대체문") {
                alerts.add(it)
                error("simulated notification failure")
            }
        assertThatThrownBy {
            service.infer(Purpose.USER_REPLY, request, 0, MockProvider.USAGE) { _, _ ->
                Fixture(TokenUsage(1, 0, 0, 5000000))
            }
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("cost bound")
        assertThat(alerts.map { it.percent }).containsExactly(80, 100)
        assertThat(service.alertFailureCount).isEqualTo(2L)
        assertBlocked(service)
    }

    private fun assertBlocked(service: GeminiSimulation = simulation) {
        assertThat(service.infer(Purpose.INFO_DESK, request, 0, MockProvider.USAGE) { _, _ -> error("closed budget") })
            .isEqualTo(SimulationResult.Blocked)
    }
}
