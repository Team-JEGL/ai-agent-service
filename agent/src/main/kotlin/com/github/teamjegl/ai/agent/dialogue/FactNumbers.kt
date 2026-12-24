package com.github.teamjegl.ai.agent.dialogue

import java.math.BigDecimal
import java.text.Normalizer

/**
 * Reads the numbers a text states, however they are written, so the output guard can compare an answer with the
 * server-decided facts (Duet-D04).
 *
 * - [normalize] folds the ways of writing a digit into one: NFKC (full-width `５`, circled `⑤`, superscripts),
 *   any other Unicode digit, Han numerals (`五千`), and drops invisible format characters (zero-width space).
 * - [values] finds ASCII numbers (thousands separators, decimals, dotted dates, Korean unit suffixes such as
 *   `5천`) and Korean numerals: Sino-Korean (`오천 원`, `이십 분`) and native (`세 개`, `열 시`, `스물다섯`).
 *   Each value is a canonical decimal string (`07` → `7`, `1,000.0` → `1000`).
 *
 * Korean numeral syllables are also everyday words (`이 일`, `한번`, `세상`), so a numeral counts when its form
 * leaves no doubt: a counter word follows (`개`, `시`, `원`…), or it is a compound or long form standing alone
 * (`오천이야`, `다섯이야`). Bare single syllables that double as common words are left alone.
 */
internal object FactNumbers {
    fun normalize(text: String): String {
        val folded = StringBuilder(text.length)
        Normalizer.normalize(text, Normalizer.Form.NFKC).codePoints().forEach { cp ->
            val type = Character.getType(cp)
            val numeric = Character.getNumericValue(cp)
            when {
                type == Character.FORMAT.toInt() -> Unit
                cp in '0'.code..'9'.code -> folded.appendCodePoint(cp)
                type in NUMBER_TYPES && numeric >= 0 -> folded.append(numeric)
                else -> folded.append(HAN[cp] ?: String(Character.toChars(cp)))
            }
        }
        return folded.toString()
    }

    /** Canonical values of every number stated in [text], which must already be [normalize]d. */
    fun values(text: String): List<String> = (ascii(text) + sinoKorean(text) + nativeKorean(text)).map(::canonical)

    /**
     * What a server fact allows an answer to say: its numbers, plus the 12-hour form of a 24-hour time (a `19:00`
     * fact lets the answer say `저녁 7시`).
     */
    fun allowed(fact: String): Set<String> {
        val text = normalize(fact)
        val twelveHour =
            HOUR.findAll(text).mapNotNull { match ->
                val hour = match.groupValues[1].toInt()
                when (hour) {
                    0 -> "12"
                    in HALF_DAY + 1 until HOURS_PER_DAY -> (hour - HALF_DAY).toString()
                    else -> null
                }
            }
        return (values(text) + twelveHour).toSet()
    }

    private fun ascii(text: String): List<BigDecimal> =
        ASCII
            .findAll(text)
            .flatMap { match ->
                val dotted = match.groups[1]?.value
                if (dotted != null) {
                    dotted.split('.').map(::BigDecimal).asSequence()
                } else {
                    val number = BigDecimal(match.groupValues[2].replace(",", ""))
                    sequenceOf(sino(match.groupValues[3], number) ?: number)
                }
            }.toList()

    private fun sinoKorean(text: String): List<BigDecimal> {
        val compound =
            SINO_COMPOUND.findAll(text).mapNotNull { match ->
                val token = match.groupValues[1]
                val counted = match.groups[2] != null
                val accepted =
                    when {
                        token == "조" || SINO_STOP.any { text.startsWith(it, match.range.first) } -> false

                        counted -> true

                        // Alone, only a compound counts (`오천이야`, but not `만` or `이만 갈게`).
                        else -> token.length > 1 && token !in SINO_BARE_STOP
                    }
                if (accepted) sino(token) else null
            }
        val single = SINO_SINGLE.findAll(text).mapNotNull { sino(it.groupValues[1]) }
        return (compound + single).toList()
    }

    private fun nativeKorean(text: String): List<BigDecimal> =
        NATIVE
            .findAll(text)
            .mapNotNull { match ->
                val tens = match.groups[1]?.value
                val unit = match.groups[2]?.value
                val spaced = match.groupValues[3].isNotEmpty()
                val counter = match.groups[4]?.value
                val stopped = NATIVE_STOP.any { text.startsWith(it, match.range.first) }
                val accepted =
                    when {
                        tens == null && unit == null -> false

                        counter != null -> spaced || (unit !in SPACED_ONLY && !stopped)

                        // Without a counter only unambiguous long forms count.
                        unit == null -> tens !in BARE_TENS_STOP

                        else -> unit !in SHORT_UNITS && !stopped
                    }
                if (accepted) BigDecimal(NATIVE_TENS[tens].orZero() + NATIVE_UNITS[unit].orZero()) else null
            }.toList()

    /** Sino-Korean numeral, optionally after an ASCII [prefix] (`5천`). Null when the syllables are no number. */
    private fun sino(
        chars: String,
        prefix: BigDecimal? = null,
    ): BigDecimal? {
        var total = BigDecimal.ZERO
        var section = BigDecimal.ZERO
        var current = prefix
        for (c in chars) {
            val digit = SINO_DIGITS[c]
            val small = SMALL_UNITS[c]
            val big = BIG_UNITS[c]
            when {
                digit != null -> {
                    if (current != null) return null
                    current = BigDecimal(digit)
                }

                small != null -> {
                    section += (current ?: BigDecimal.ONE) * BigDecimal(small)
                    current = null
                }

                big != null -> {
                    val part = section + (current ?: BigDecimal.ZERO)
                    total += (if (part.signum() == 0) BigDecimal.ONE else part) * BigDecimal.TEN.pow(big)
                    section = BigDecimal.ZERO
                    current = null
                }
            }
        }
        return total + section + (current ?: BigDecimal.ZERO)
    }

    private fun canonical(value: BigDecimal): String = value.stripTrailingZeros().toPlainString()

    private fun Int?.orZero() = this ?: 0

    private const val HALF_DAY = 12
    private const val HOURS_PER_DAY = 24

    private val NUMBER_TYPES =
        setOf(
            Character.DECIMAL_DIGIT_NUMBER.toInt(),
            Character.LETTER_NUMBER.toInt(),
            Character.OTHER_NUMBER.toInt(),
        )

    private val HAN: Map<Int, String> =
        mapOf(
            '零' to "영",
            '〇' to "영",
            '一' to "일",
            '二' to "이",
            '三' to "삼",
            '四' to "사",
            '五' to "오",
            '六' to "육",
            '七' to "칠",
            '八' to "팔",
            '九' to "구",
            '十' to "십",
            '百' to "백",
            '千' to "천",
            '万' to "만",
            '萬' to "만",
            '億' to "억",
            '兆' to "조",
            '円' to "원",
        ).mapKeys { it.key.code }

    private val SINO_DIGITS =
        mapOf('영' to 0, '공' to 0, '일' to 1, '이' to 2, '삼' to 3, '사' to 4, '오' to 5, '육' to 6, '륙' to 6) +
            mapOf('칠' to 7, '팔' to 8, '구' to 9)
    private val SMALL_UNITS = mapOf('십' to 10, '백' to 100, '천' to 1000)
    private val BIG_UNITS = mapOf('만' to 4, '억' to 8, '조' to 12)

    private val NATIVE_TENS =
        mapOf("열" to 10, "스물" to 20, "스무" to 20, "서른" to 30, "마흔" to 40, "쉰" to 50) +
            mapOf("예순" to 60, "일흔" to 70, "여든" to 80, "아흔" to 90)
    private val NATIVE_UNITS =
        mapOf("하나" to 1, "한" to 1, "둘" to 2, "두" to 2, "셋" to 3, "세" to 3, "석" to 3, "서" to 3) +
            mapOf("넷" to 4, "네" to 4, "넉" to 4, "다섯" to 5, "닷" to 5, "여섯" to 6, "엿" to 6) +
            mapOf("일곱" to 7, "여덟" to 8, "아홉" to 9)

    /** Forms that only ever precede a counter. */
    private val SHORT_UNITS = setOf("한", "두", "세", "네", "석", "서", "넉", "닷", "엿")

    /** Rare short forms that are counted only when written apart from their counter (`석 달`). */
    private val SPACED_ONLY = setOf("석", "서", "넉", "닷", "엿")

    /** Tens that are everyday words on their own (`열` open, `쉰` hoarse). */
    private val BARE_TENS_STOP = setOf("열", "쉰")

    /** Words that start like a native numeral (and counter) but are not numbers. */
    private val NATIVE_STOP =
        listOf("하나도", "한번", "한시적", "한시도", "한시바", "한시름", "한층", "한때", "세대", "세배", "세분", "열대", "두건", "두말")

    /** Words that start like a Sino-Korean numeral but are not numbers. */
    private val SINO_STOP = listOf("만일", "만점", "만세", "천만에", "천사", "만사", "천천", "만만", "천장", "천대")

    /** Words that are numbers only when a counter follows (`이만 원`, but `이만 갈게`). */
    private val SINO_BARE_STOP = setOf("이만", "오만")

    private const val COUNTERS =
        "번째|시간|개월|주일|퍼센트|골드|군데|차례|마리|가지|프로|원|개|번|명|시|분|초|일|월|년|등|위|장|살|세|주|달|회|점|권|잔|병|판|곳|배|칸|줄|층|건|표|대|쌍|겹|G"
    private const val NATIVE_COUNTERS =
        "번째|시간|개월|주일|골드|군데|차례|마리|가지|사람|개|번|명|시|분|등|위|장|살|주|달|회|점|권|잔|병|판|곳|배|칸|줄|층|건|표|대|쌍|겹|G"

    /** What may follow a counter: the end of the word or a particle or ending. */
    private const val AFTER =
        "(?=$|[^가-힣]|이|가|은|는|을|를|도|만|에|의|과|와|로|으로|야|씩|째|쯤|까지|부터|나|밖|정도|동안|간|전|후|뒤|짜리|요|예요|" +
            "입니다|고|면|라|인|지|다|였|랑|하고|마다|당|보다|처럼|만큼|든|래|네|니|죠|군|께)"

    /** What may follow a numeral standing alone. */
    private const val ALONE = "(?=$|[^가-힣]|이|가|은|는|을|를|도|만|에|의|과|와|로|야|씩|째|서|뿐|입니다|예요)"

    private const val SINO_DIGIT_CHARS = "영공일이삼사오육륙칠팔구"
    private const val SINO_UNIT_CHARS = "십백천만억조"
    private const val NOT_AFTER_WORD = "(?<![가-힣0-9])"

    private val ASCII = Regex("(\\d+(?:\\.\\d+){2,})|(\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)([$SINO_UNIT_CHARS]*)")
    private val HOUR = Regex("(?<!\\d)(\\d{1,2})\\s*(?::\\d{2}|시)")

    /** A Sino-Korean numeral with a unit syllable (`오천`, `만`, `이십`), with or without a counter. */
    private val SINO_COMPOUND =
        Regex(
            "$NOT_AFTER_WORD([$SINO_DIGIT_CHARS]*[$SINO_UNIT_CHARS][$SINO_DIGIT_CHARS$SINO_UNIT_CHARS]*)" +
                "(?:\\s?($COUNTERS)$AFTER|$ALONE)",
        )

    /** A lone Sino-Korean digit written apart from its counter (`오 분`). `이`, `일` and `공` are everyday words. */
    private val SINO_SINGLE = Regex("$NOT_AFTER_WORD([영삼사오육륙칠팔구])\\s+(?:$COUNTERS)$AFTER")

    private val NATIVE =
        Regex(
            "$NOT_AFTER_WORD(열|스물|스무|서른|마흔|쉰|예순|일흔|여든|아흔)?" +
                "(하나|다섯|여섯|일곱|여덟|아홉|한|둘|두|셋|세|석|서|넷|네|넉|닷|엿)?" +
                "(?:(\\s?)($NATIVE_COUNTERS)$AFTER|$ALONE)",
        )
}
