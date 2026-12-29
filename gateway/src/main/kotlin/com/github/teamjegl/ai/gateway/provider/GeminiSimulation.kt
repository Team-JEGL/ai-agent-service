package com.github.teamjegl.ai.gateway.provider

import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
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
        require(usage.inputTokens >= 0 && usage.outputTokens >= 0 && usage.reasoningTokens >= 0)
        val input = inputUsdPerMillion * usage.inputTokens.toBigDecimal()
        val output = outputUsdPerMillion * (usage.outputTokens.toBigDecimal() + usage.reasoningTokens.toBigDecimal())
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
 * Reserve a trusted per-attempt upper bound before running the fixture outside the lock.
 * Failed attempts consume a daily slot and their reported usage. Unknown usage costs the full reservation.
 * No Spring or provider registration.
 */
internal class GeminiSimulation(
    private val clock: Clock,
    private val prices: Map<GeminiModel, TokenPrices>,
    private val approvedFallback: String,
    private val alert: (BudgetAlert) -> Unit,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    var alertFailureCount = 0L
        private set

    private val kst = ZoneId.of("Asia/Seoul")
    private var day = clock.instant().atZone(kst).toLocalDate()
    private var calls = 0
    private var budget = Budget(YearMonth.from(day))

    private class Budget(
        val month: YearMonth,
    ) {
        var spent = BigDecimal.ZERO
        var reserved = BigDecimal.ZERO
    }

    private data class Reservation(
        val budget: Budget,
        val model: GeminiModel,
        val prices: TokenPrices,
        val amount: BigDecimal,
    )

    init {
        require(approvedFallback.isNotBlank() && prices.keys.containsAll(GeminiModel.entries))
    }

    fun infer(
        purpose: Purpose,
        request: ProviderRequest,
        previousAiReplies: Int,
        maxUsagePerAttempt: TokenUsage,
        fixture: (GeminiModel, ProviderRequest) -> Fixture,
    ): SimulationResult {
        require(previousAiReplies >= 0)
        if (previousAiReplies >= 2) return SimulationResult.Blocked
        val first = attempt(purpose, request, maxUsagePerAttempt, fixture) ?: return SimulationResult.Blocked
        val (model, response) =
            if (first.second.failure in retryable) {
                attempt(purpose, request, maxUsagePerAttempt, fixture) ?: first
            } else {
                first
            }
        val failed = response.failure != null
        return SimulationResult.Reply(if (failed) approvedFallback else response.output, model, failed)
    }

    private fun attempt(
        purpose: Purpose,
        request: ProviderRequest,
        maxUsage: TokenUsage,
        fixture: (GeminiModel, ProviderRequest) -> Fixture,
    ): Pair<GeminiModel, Fixture>? {
        val reservation = reserve(purpose, request.deadline, maxUsage) ?: return null
        var charge = reservation.amount
        try {
            val response = fixture(reservation.model, request)
            // A broken fixture bound must not hide known usage from the finally block.
            charge = reservation.prices.estimate(response.usage)
            require(charge <= reservation.amount) { "Fixture exceeded its declared cost bound" }
            return reservation.model to response
        } finally {
            settle(reservation, charge)
        }
    }

    @Synchronized
    private fun reserve(
        purpose: Purpose,
        deadline: Instant,
        maxUsage: TokenUsage,
    ): Reservation? {
        val now = clock.instant()
        val today = now.atZone(kst).toLocalDate()
        if (today < day || !now.isBefore(deadline)) return null
        if (today > day) {
            day = today
            calls = 0
            val month = YearMonth.from(day)
            if (month > budget.month) budget = Budget(month)
        }
        val limit = if (purpose == Purpose.INFO_DESK) DAILY else GENERAL
        val model = if (purpose == Purpose.RECORD_REACTION && budget.spent >= WARNING) GeminiModel.FLASH_LITE_3_5 else purpose.model
        val rates = prices.getValue(model)
        val amount = rates.estimate(maxUsage)
        val committed = budget.spent + budget.reserved
        if (calls >= limit || committed >= CAP || committed + amount > CAP) return null
        calls++
        budget.reserved += amount
        return Reservation(budget, model, rates, amount)
    }

    // A late completion belongs to the month that admitted it, even across a KST rollover.
    @Synchronized
    private fun settle(
        reservation: Reservation,
        charge: BigDecimal,
    ) {
        val account = reservation.budget
        val before = account.spent
        account.reserved -= reservation.amount
        val after = before + charge
        account.spent = after
        if (before < WARNING && after >= WARNING) deliver(BudgetAlert(account.month, WARNING_PERCENT))
        if (before < CAP && after >= CAP) deliver(BudgetAlert(account.month, 100))
    }

    // Each threshold is independent. Do not log callback messages or mask the inference outcome.
    @Suppress("TooGenericExceptionCaught")
    private fun deliver(event: BudgetAlert) {
        try {
            alert(event)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            recordFailure(event)
        } catch (_: Exception) {
            recordFailure(event)
        }
    }

    private fun recordFailure(event: BudgetAlert) {
        alertFailureCount++
        log.warn("Simulation budget notification failed month={} percent={}", event.month, event.percent)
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
