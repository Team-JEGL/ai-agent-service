package com.github.teamjegl.ai.gateway.provider

import java.math.BigDecimal
import java.time.Clock
import java.time.YearMonth
import java.time.ZoneId

internal enum class GeminiModel { FLASH_3_8, FLASH_LITE_3_5 }

internal enum class Purpose(
    val model: GeminiModel = GeminiModel.FLASH_3_8,
) {
    INFO_DESK,
    USER_REPLY,
    RECORD_REACTION,
    PRAYER_REPLY,
    CHRONICLE,
    NEWSPAPER,
    VILLAGE_STORY,
    MEETING_NOTICE(GeminiModel.FLASH_LITE_3_5),
    MONOLOGUE(GeminiModel.FLASH_LITE_3_5),
    SMALL_STORY(GeminiModel.FLASH_LITE_3_5),
}

private const val PER_MILLION_SCALE = 6

internal data class TokenPrices(
    val inputUsdPerMillion: BigDecimal,
    val outputUsdPerMillion: BigDecimal,
) {
    init {
        require(inputUsdPerMillion.signum() >= 0 && outputUsdPerMillion.signum() >= 0)
    }

    fun estimate(usage: TokenUsage): BigDecimal {
        require(usage.inputTokens >= 0 && usage.outputTokens >= 0)
        val input = inputUsdPerMillion * usage.inputTokens.toBigDecimal()
        val output = outputUsdPerMillion * usage.outputTokens.toBigDecimal()
        return (input + output).movePointLeft(PER_MILLION_SCALE)
    }
}

internal enum class SimulatedFailure { TIMEOUT, BUSY, SAFETY, OTHER }

internal data class Fixture(
    val usage: TokenUsage,
    val failure: SimulatedFailure? = null,
    val output: String = MockProvider.OUTPUT,
)

internal data class BudgetAlert(
    val month: YearMonth,
    val percent: Int,
)

internal sealed interface SimulationResult {
    data object Blocked : SimulationResult

    data class Reply(
        val text: String,
        val model: GeminiModel,
        val fallback: Boolean,
    ) : SimulationResult
}

/**
 * Explicitly constructed offline only. One shared instance per simulation, across all purposes.
 * Fixture usage is known before dispatch, so the synchronized admission can charge exact costs
 * (including failed attempts) without holding a lock over any I/O. No Spring or provider registration.
 */
internal class GeminiSimulation(
    private val clock: Clock,
    private val prices: Map<GeminiModel, TokenPrices>,
    private val approvedFallback: String,
    private val alert: (BudgetAlert) -> Unit,
) {
    private val kst = ZoneId.of("Asia/Seoul")
    private var day = clock.instant().atZone(kst).toLocalDate()
    private var calls = 0
    private var spent = BigDecimal.ZERO

    init {
        require(approvedFallback.isNotBlank() && prices.keys.containsAll(GeminiModel.entries))
    }

    fun infer(
        purpose: Purpose,
        request: ProviderRequest,
        previousAiReplies: Int,
        fixture: (GeminiModel, ProviderRequest) -> Fixture,
    ): SimulationResult {
        require(previousAiReplies >= 0)
        if (previousAiReplies >= 2) return SimulationResult.Blocked
        val first = admit(purpose, request, fixture) ?: return SimulationResult.Blocked
        val (model, response) =
            if (first.second.failure in retryable) {
                admit(purpose, request, fixture) ?: first
            } else {
                first
            }
        val failed = response.failure != null
        return SimulationResult.Reply(if (failed) approvedFallback else response.output, model, failed)
    }

    @Synchronized
    private fun admit(
        purpose: Purpose,
        request: ProviderRequest,
        fixture: (GeminiModel, ProviderRequest) -> Fixture,
    ): Pair<GeminiModel, Fixture>? {
        val now = clock.instant().atZone(kst)
        val month = YearMonth.from(now)
        if (month != YearMonth.from(day)) spent = BigDecimal.ZERO
        if (day != now.toLocalDate()) {
            day = now.toLocalDate()
            calls = 0
        }
        val limit = if (purpose == Purpose.INFO_DESK) DAILY else GENERAL
        if (calls >= limit || spent >= CAP || !now.toInstant().isBefore(request.deadline)) return null
        val model = if (purpose == Purpose.RECORD_REACTION && spent >= WARNING) GeminiModel.FLASH_LITE_3_5 else purpose.model
        val response = fixture(model, request)
        val next = spent + prices.getValue(model).estimate(response.usage)
        if (next > CAP) return null
        val before = spent
        calls++
        spent = next
        if (before < WARNING && next >= WARNING) alert(BudgetAlert(month, WARNING_PERCENT))
        if (next >= CAP) alert(BudgetAlert(month, 100))
        return model to response
    }

    private companion object {
        const val WARNING_PERCENT = 80
        const val GENERAL = 120
        const val DAILY = 150
        val WARNING = BigDecimal("8")
        val CAP = BigDecimal.TEN
        val retryable = setOf(SimulatedFailure.TIMEOUT, SimulatedFailure.BUSY)
    }
}
