package com.github.teamjegl.ai.agent.dialogue

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * A server-verified value one answer may state (a price, a date, a time, a count, a reward). The model never sees
 * [value]: the prompt names the fact as the placeholder `{{name}}` with its [description], the model writes the
 * placeholder, and the server fills in the value after the answer has passed the guard (Duet-D04, AMC §2).
 */
data class Fact(
    val name: String,
    val description: String,
    val value: FactValue,
) {
    init {
        require(NAME.matches(name)) { "fact name must match ${NAME.pattern}" }
        require(description.isNotBlank() && description.length <= MAX_DESCRIPTION) { "fact description must be 1..$MAX_DESCRIPTION chars" }
        require(description.none(Char::isISOControl)) { "fact description must not contain control characters" }
    }

    /** The placeholder the model writes for this fact. */
    val placeholder: String get() = "{{$name}}"

    companion object {
        /** Lower-case letters and underscores only, so a placeholder never carries a digit. */
        val NAME = Regex("[a-z][a-z_]{0,31}")
        const val MAX_DESCRIPTION = 100
    }
}

/** A fact value and its one written form. Times are written in KST, the village clock's zone (Duet-D75). */
sealed interface FactValue {
    fun format(): String

    /** An amount of in-game gold: `1,000G`. */
    data class Gold(
        val amount: Long,
    ) : FactValue {
        init {
            require(amount >= 0) { "amount must not be negative" }
        }

        override fun format() = "${grouped(amount)}G"
    }

    /** An amount of won: `1,000원`. */
    data class Won(
        val amount: Long,
    ) : FactValue {
        init {
            require(amount >= 0) { "amount must not be negative" }
        }

        override fun format() = "${grouped(amount)}원"
    }

    /** A count with its Korean counter: `3개`, `2명`. */
    data class Count(
        val amount: Long,
        val counter: String,
    ) : FactValue {
        init {
            require(amount >= 0) { "amount must not be negative" }
            require(COUNTER.matches(counter)) { "counter must be 1..4 Hangul syllables" }
        }

        override fun format() = "${grouped(amount)}$counter"
    }

    /** A whole percentage: `50%`. */
    data class Percent(
        val value: Int,
    ) : FactValue {
        init {
            require(value in 0..MAX_PERCENT) { "percent must be 0..$MAX_PERCENT" }
        }

        override fun format() = "$value%"
    }

    /** A calendar date: `2026년 12월 25일`. */
    data class Date(
        val date: LocalDate,
    ) : FactValue {
        override fun format() = "${date.year}년 ${date.monthValue}월 ${date.dayOfMonth}일"
    }

    /** A time of day in KST: `19시`, `19시 30분`. */
    data class Time(
        val at: Instant,
    ) : FactValue {
        override fun format() = clock(at)
    }

    /** A date and time in KST: `2026년 12월 25일 19시 30분`. */
    data class DateTime(
        val at: Instant,
    ) : FactValue {
        override fun format() = "${Date(at.atZone(KST).toLocalDate()).format()} ${clock(at)}"
    }

    companion object {
        val KST: ZoneId = ZoneId.of("Asia/Seoul")
        private val COUNTER = Regex("[가-힣]{1,4}")
        private const val MAX_PERCENT = 1000

        private fun grouped(amount: Long) = String.format(Locale.ROOT, "%,d", amount)

        private fun clock(at: Instant): String {
            val time = at.atZone(KST)
            return if (time.minute == 0) "${time.hour}시" else "${time.hour}시 ${time.minute}분"
        }
    }
}
