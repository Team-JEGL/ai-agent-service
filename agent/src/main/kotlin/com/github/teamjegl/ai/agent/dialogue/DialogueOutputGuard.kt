package com.github.teamjegl.ai.agent.dialogue

import org.springframework.stereotype.Component

/** Why an answer was held back. Codes only; the answer text is never logged or stored with them. */
enum class FlawViolation {
    /** A self-correction in a sentence about a number, date, rule, reward, verdict or price. */
    STAGED_FACT_ERROR,

    /** The answer is put off to later. */
    DEFERRED_ANSWER,

    /** The answer acts out a forgotten promise. */
    FORGOTTEN_PROMISE,

    /** A number that is not among the server-provided facts for this answer. */
    UNVERIFIED_FACT,
}

data class GuardVerdict(
    val violations: Set<FlawViolation>,
) {
    val passed: Boolean get() = violations.isEmpty()
}

/**
 * Output side of the conversation flaw policy (Duet-D04). The prompt ([FlawPolicy]) asks the model to keep its
 * flaws to tone; this guard checks the answer before anyone sees it and holds it back on any sign of a forbidden
 * flaw. It is deliberately strict: a false alarm only costs a fallback answer, while a staged mistake about a
 * reward or a rule misleads a user (AMC §2: hold back when in doubt).
 *
 * Allowed flaws pass: verbal tics, moods, and a slip corrected in the same answer as long as the answer has no
 * number, date, rule, reward, verdict or price in it.
 */
@Component
class DialogueOutputGuard {
    /**
     * [facts] are the server-decided values this answer may state (for example a price, a date or a time the
     * caller looked up). When given, every number in the answer must be one of the numbers in them; when null,
     * numbers are not cross-checked.
     *
     * Both sides are read by [FactNumbers]: the answer is NFKC-normalised first, so full-width, circled and other
     * Unicode digits, Han numerals and Korean numerals (`오천 원`, `세 개`, `열 시`) are numbers too, and a fact
     * such as `2026-12-24`, `19:00` or `1,000G` allows exactly the numbers it holds.
     */
    fun check(
        answer: String,
        facts: Set<String>? = null,
    ): GuardVerdict {
        val text = FactNumbers.normalize(answer)
        val numbers = FactNumbers.values(text)
        val violations = mutableSetOf<FlawViolation>()
        if (stagedFact(text, numbers)) violations += FlawViolation.STAGED_FACT_ERROR
        if (DEFERRAL.any { it.containsMatchIn(text) }) violations += FlawViolation.DEFERRED_ANSWER
        if (FORGETTING.any { it.containsMatchIn(text) }) violations += FlawViolation.FORGOTTEN_PROMISE
        if (facts != null) {
            val allowed = facts.flatMap(FactNumbers::allowed).toSet()
            if (numbers.any { it !in allowed }) violations += FlawViolation.UNVERIFIED_FACT
        }
        return GuardVerdict(violations)
    }

    /**
     * A correction anywhere in the answer, in an answer that states a fact anywhere. Answers are short, and a
     * filler sentence between the fact and the correction ("마감은 내일이야. 잠깐만. 아차, 착각했어.") must not
     * hide it.
     *
     * Relative days (`오늘`, `내일`…) are everyday words, so one of them alone, before the correction, does not make
     * the answer a fact answer ("오늘 도서관은 동쪽이야. 아, 아니 서쪽!" is an allowed slip). Two of them, or one
     * at or after the correction, do ("모임은 내일이 아니라 모레야.").
     */
    private fun stagedFact(
        text: String,
        numbers: List<String>,
    ): Boolean {
        val correction = CORRECTION.mapNotNull { it.find(text)?.range?.first }.minOrNull() ?: return false
        if (numbers.isNotEmpty() || FACT.any { it.containsMatchIn(text) }) return true
        val days = RELATIVE_DAY.findAll(text).map { it.range.first }.toList()
        return days.size >= 2 || days.any { it >= correction }
    }

    private companion object {
        /** Markers of correcting oneself mid-answer. */
        val CORRECTION =
            listOf(
                Regex("(?<![가-힣])아니(?![가-힣])"),
                Regex("아니(라|고|지|다|었|구나|네)"),
                Regex("잘못\\s*(말|얘기|알려|안내|봤|읽|들|전했|적)"),
                Regex("정정"),
                Regex("헷갈"),
                Regex("착각"),
                Regex("혼동"),
                Regex("아차|앗차"),
                Regex("(?<![가-힣])아\\s?참(?![가-힣])"),
                Regex("틀렸|틀린\\s*(말|거|것|정보)"),
                Regex("실수(했|였|를\\s*했|해\\s*버렸)|(내|제)\\s*실수"),
                Regex("다시\\s*말(하|할|해|씀)|고쳐\\s*(말|줄|드릴)|바로잡|수정(할게|할께|할게요|합니다|해\\s*줄게)"),
            )

        /**
         * Dates and the server-decided domains (rules, rewards, verdicts, prices), besides the numbers [FactNumbers]
         * reads. The numeral patterns here are looser on purpose: only an answer that also corrects itself is held.
         * `이`, `일` and `사` are left out, being everyday words (`이번`, `일정`, `사장`).
         */
        val FACT =
            listOf(
                Regex("[삼오육칠팔구십백천만억조]\\s*(원|개|번|명|시|분|초|일|월|년|등|위|회|점|장|살|세|주|달|골드)"),
                Regex(
                    "(하나|한|둘|두|셋|세|넷|네|다섯|여섯|일곱|여덟|아홉|열|스물|스무|서른|마흔|쉰|예순|일흔|여든|아흔)\\s*" +
                        "(개|번|명|시|분|장|등|주|달|살|권|마리|회|점|배|가지|곳|사람)",
                ),
                Regex("[월화수목금토일]요일|날짜|기한|마감"),
                Regex(
                    "규칙|규정|약관|보상|상금|포상|경품|배지|칭호|판결|판정|심판|배심|투표|당첨|순위|등수|점수|" +
                        "가격|값|비용|요금|수수료|참가비|환불|할인",
                ),
                Regex("(^|[^A-Za-z])G([^A-Za-z]|$)|골드"),
            )

        /** Relative days: a fact only in the cases [stagedFact] describes. */
        val RELATIVE_DAY = Regex("오늘|내일|모레|글피|어제|그제|그저께|(지난|다음|이번)\\s*주")

        /** Putting the answer off ("I'll tell you later", "let me check and get back to you"). */
        val DEFERRAL =
            listOf(
                Regex("(나중에|이따가?|다음에|내일|조금\\s*(있다가?|뒤에)|좀\\s*(있다가?|뒤에))\\s*(다시\\s*)?(알려|말해|답해|대답해|설명해|가르쳐|얘기해)"),
                Regex("(확인|알아)\\s*(해\\s*)?보고\\s*(다시\\s*)?(알려|말해|답해|대답해|연락)"),
                Regex("다음에\\s*(답|대답)"),
            )

        /** Acting out a forgotten promise. */
        val FORGETTING =
            listOf(
                Regex("깜빡\\s*(했|잊|해\\s*버렸)"),
                Regex("까먹(었|어\\s*버렸)"),
                Regex("잊어\\s*버렸"),
                Regex("잊었(어|다|네|구나|지)"),
            )
    }
}
