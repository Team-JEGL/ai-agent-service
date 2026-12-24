package com.github.teamjegl.ai.agent.dialogue

import java.text.Normalizer

/**
 * Finds numbers the model wrote itself. Under the placeholder scheme ([Fact]) a model answer states no number at
 * all; every server-verified value arrives through a placeholder. So this does not read numbers or compare them
 * with anything. It only decides, by three fixed rules, whether the text contains one:
 *
 * 1. a digit in any script (ASCII, full-width `５`, circled `⑤`, `❺`, Arabic-Indic `٥`, Roman `Ⅻ`…), read after
 *    NFKC and before it;
 * 2. a Han numeral (`五`, `千`, `㊄` after NFKC);
 * 3. a Korean numeral word directly followed by a numeral unit (`오천 원`, `세 개`, `열두시`, `오월 칠일`):
 *    numeral syllables at the start of a word, at most one space, a unit from [UNITS], and then the end of the
 *    word or a particle.
 *
 * There is no list of everyday words: `이분`, `사원`, `오일` count as numbers because they are a numeral and a
 * unit, while a Korean numeral with no unit (`오천이야`, `하나만`) does not count. That residual risk is
 * documented in the README instead of being patched word by word.
 */
internal object LiteralNumbers {
    /** NFKC with invisible format characters (zero-width space) dropped, so they cannot split a number. */
    fun normalize(text: String): String {
        val folded = StringBuilder(text.length)
        Normalizer.normalize(text, Normalizer.Form.NFKC).codePoints().forEach { cp ->
            if (Character.getType(cp) != Character.FORMAT.toInt()) folded.appendCodePoint(cp)
        }
        return folded.toString()
    }

    /**
     * Whether [raw] — or its [normalized] form, with placeholders already taken out — contains a number the model
     * wrote. The raw text is read too because NFKC turns some numerals into letters (`Ⅻ` → `XII`).
     */
    fun containsAny(
        raw: String,
        normalized: String,
    ): Boolean =
        raw.codePoints().anyMatch(::isDigit) ||
            normalized.codePoints().anyMatch { isDigit(it) || it in HAN_NUMERALS } ||
            KOREAN.containsMatchIn(normalized)

    private fun isDigit(cp: Int) = Character.getType(cp) in DIGIT_TYPES

    private val DIGIT_TYPES =
        setOf(Character.DECIMAL_DIGIT_NUMBER.toInt(), Character.LETTER_NUMBER.toInt(), Character.OTHER_NUMBER.toInt())

    private val HAN_NUMERALS: Set<Int> =
        "零〇一二三四五六七八九十百千万萬億兆壹貳參肆伍陸柒捌玖拾佰仟".codePoints().toArray().toSet()

    /** Korean numeral syllables and words, Sino-Korean and native. `영`/`공` (zero) are left out (`영원`, `공원`). */
    const val NUMERALS =
        "다섯|여섯|일곱|여덟|아홉|하나|스물|스무|서른|마흔|예순|일흔|여든|아흔|한|둘|두|셋|세|석|넷|네|넉|열|쉰|" +
            "[일이삼사오육륙칠팔구십백천만억조]"

    /**
     * Units of the server-decided domains: money, share, dates and times, counts, rank, score, multiples. The
     * single knob of rule 3; longer units first so `시간` is not read as `시`.
     */
    const val UNITS = "번째|퍼센트|골드|프로|개월|주일|시간|[Gg%]|원|년|월|일|시|분|초|개|명|등|점|배|장|달"

    /**
     * What may follow the unit: the end of the word (not a Latin letter, so `이 game` is no `G`), or the first
     * syllable of a particle or copula.
     */
    const val AFTER_UNIT = "(?=$|[^가-힣A-Za-z]|[이가은는을를에의도만과와로으야예입요쯤씩째까부짜전후뒤동정마밖인])"

    private val KOREAN = Regex("(?<![가-힣])(?:$NUMERALS)+\\s?(?:$UNITS)$AFTER_UNIT")
}
