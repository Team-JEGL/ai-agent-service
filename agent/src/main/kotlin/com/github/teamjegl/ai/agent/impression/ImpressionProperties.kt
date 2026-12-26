package com.github.teamjegl.ai.agent.impression

/** Score range of an AI's impression of a user (Duet-D05), also checked in V5__ai_impression.sql. */
val IMPRESSION_SCORES = -10..10

/**
 * Where one AI's impression turns into the next stage. Each persona can set its own in the private persona file:
 * AIs differ in how fast they warm to someone.
 */
data class ImpressionThresholds(
    val distantAt: Int = DEFAULT_DISTANT_AT,
    val familiarAt: Int = DEFAULT_FAMILIAR_AT,
    val closeAt: Int = DEFAULT_CLOSE_AT,
) {
    init {
        require(distantAt in IMPRESSION_SCORES && closeAt in IMPRESSION_SCORES) { "impression thresholds must be within the score range" }
        require(distantAt < 0 && familiarAt in 1..<closeAt) { "impression thresholds must follow distant < 0 < familiar < close" }
    }

    fun stageOf(score: Int): ImpressionStage =
        when {
            score <= distantAt -> ImpressionStage.DISTANT
            score >= closeAt -> ImpressionStage.CLOSE
            score >= familiarAt -> ImpressionStage.FAMILIAR
            else -> ImpressionStage.NEUTRAL
        }

    companion object {
        const val DEFAULT_DISTANT_AT = -4
        const val DEFAULT_FAMILIAR_AT = 3
        const val DEFAULT_CLOSE_AT = 7
    }
}

/**
 * AI impressions (`ai.agent.impression`, Duet-D05). Off by default and to be kept off until the retention period
 * is decided (Q-14, D-V41-119). Every number is a lab hypothesis to be tuned with real data.
 *
 * One village day moves an impression by at most [maxDailyChange], however much the user talked.
 */
data class ImpressionProperties(
    val enabled: Boolean = false,
    val talkedWeight: Int = 1,
    val unfriendlyWeight: Int = DEFAULT_UNFRIENDLY_WEIGHT,
    val maxDailyChange: Int = 1,
    val batchSize: Int = DEFAULT_BATCH_SIZE,
    val thresholds: ImpressionThresholds = ImpressionThresholds(),
) {
    init {
        require(talkedWeight >= 0 && unfriendlyWeight <= 0) { "impression weights must keep their sign" }
        require(maxDailyChange in 1..IMPRESSION_SCORES.last && batchSize > 0)
    }

    fun weightOf(signal: ImpressionSignal): Int =
        when (signal) {
            ImpressionSignal.TALKED -> talkedWeight
            ImpressionSignal.UNFRIENDLY -> unfriendlyWeight
        }

    companion object {
        const val DEFAULT_UNFRIENDLY_WEIGHT = -3
        const val DEFAULT_BATCH_SIZE = 200
    }
}
