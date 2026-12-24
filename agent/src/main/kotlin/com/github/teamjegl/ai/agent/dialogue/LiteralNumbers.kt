package com.github.teamjegl.ai.agent.dialogue

import java.text.Normalizer

/**
 * Finds numbers the model wrote itself. Under the placeholder scheme ([Fact]) a model answer states no number at
 * all; every server-verified value arrives through a placeholder. So this does not read numbers or compare them
 * with anything. It only decides, by fixed rules, whether the text contains one:
 *
 * 1. a digit in any script (ASCII, full-width `５`, circled `⑤`, `❺`, Arabic-Indic `٥`, Roman `Ⅻ`…), read after
 *    NFKC and before it;
 * 2. a Han numeral (`五`, `千`, `㊄` after NFKC);
 * 3. a Korean numeral word at the start of a word, at most one space, and a numeral unit — whatever follows the
 *    unit (`오천 원보다`, `열 시네요`, `세 개라고`, `삼 일간`). Units come in two kinds:
 *    - [UNITS] take any numeral (`이 분`, `오 일`, `삼 점`, `오천 원`);
 *    - [NATIVE_UNITS] count with native numerals (`두 시`, `세 개`, `한 달`, `두 시간`) or with compounds and
 *      `십백천만억조` (`십이 시`, `백 개`), never with one Sino-Korean digit alone. So one digit syllable before
 *      them is no number: the honorific `-시-` (`오시는`, `사시는`), `일시`, `이 시간`, `이 달`, `사 달라고`;
 * 4. the month names `유월` and `시월`.
 *
 * There is no list of everyday words: `이분`, `사원`, `만일`, `이 일은` count as numbers because they are a
 * numeral and a unit that really can mean a number (`이 분` is two minutes), while a Korean numeral with no unit
 * (`오천이야`, `하나만`) does not count. Both are documented in the README instead of being patched word by word.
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

    /** One Sino-Korean digit syllable: no number before a [NATIVE_UNITS] unit when it stands alone. */
    const val SINO_DIGIT = "[일이삼사오육륙칠팔구]"

    /**
     * Units of the server-decided domains that take any numeral: money, share, dates, minutes and seconds, people,
     * rank, score, multiples. Longer units first so `개월` is not read as `개`. `G` is not followed by a Latin
     * letter (`Game`).
     */
    const val UNITS = "퍼센트|골드|프로|개월|주일|G(?![A-Za-z])|%|원|년|월|일|분|초|명|등|점|배"

    /** Units counted with native numerals: hours, durations, months as a count, items, sheets, ordinals. */
    const val NATIVE_UNITS = "번째|시간|시|개|장|달"

    private val KOREAN =
        Regex(
            "(?<![가-힣])(?:" +
                "(?:$NUMERALS)+\\s?(?:$UNITS)|" +
                "(?!$SINO_DIGIT\\s?(?:$NATIVE_UNITS))(?:$NUMERALS)+\\s?(?:$NATIVE_UNITS)|" +
                "[유시]\\s?월)",
        )
}
