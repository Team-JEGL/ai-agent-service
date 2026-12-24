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
 * Allowed flaws pass: verbal tics, moods, and a slip corrected in the same answer as long as the sentence has no
 * number, date, rule, reward, verdict or price in it.
 */
@Component
class DialogueOutputGuard {
    /**
     * [facts] are the server-decided values this answer may state (for example a price or a date the caller looked
     * up). When given, every number in the answer must be one of them; when null, numbers are not cross-checked.
     */
    fun check(
        answer: String,
        facts: Set<String>? = null,
    ): GuardVerdict {
        val violations = mutableSetOf<FlawViolation>()
        val sentences = answer.split(SENTENCE_BREAK).filter { it.isNotBlank() }
        // A correction is about the sentence it is in or the one just before it.
        val stagedFact =
            sentences.indices.any { index ->
                CORRECTION.any { it.containsMatchIn(sentences[index]) } &&
                    listOfNotNull(sentences.getOrNull(index - 1), sentences[index]).any { s -> FACT.any { it.containsMatchIn(s) } }
            }
        if (stagedFact) violations += FlawViolation.STAGED_FACT_ERROR
        if (DEFERRAL.any { it.containsMatchIn(answer) }) violations += FlawViolation.DEFERRED_ANSWER
        if (FORGETTING.any { it.containsMatchIn(answer) }) violations += FlawViolation.FORGOTTEN_PROMISE
        if (facts != null) {
            val allowed = facts.map(::normalize).toSet()
            if (NUMBER.findAll(answer).any { normalize(it.value) !in allowed }) violations += FlawViolation.UNVERIFIED_FACT
        }
        return GuardVerdict(violations)
    }

    private fun normalize(number: String) = number.replace(",", "").trimEnd('.')

    private companion object {
        val SENTENCE_BREAK = Regex("(?<=[.!?。…~])\\s+|\\n+")
        val NUMBER = Regex("\\d[\\d,]*(\\.\\d+)?")

        /** Markers of correcting oneself mid-answer. */
        val CORRECTION =
            listOf(
                Regex("(^|\\s)아[,.]*\\s*아니"),
                Regex("아니\\s*아니"),
                Regex("잘못\\s*말했"),
                Regex("정정"),
                Regex("헷갈렸"),
                Regex("착각했"),
                Regex("아차"),
                Regex("틀렸(어|다|네|구나)"),
            )

        /** Numbers, dates and the server-decided domains (rules, rewards, verdicts, prices). */
        val FACT =
            listOf(
                Regex("\\d"),
                Regex("[일이삼사오육칠팔구십백천만]\\s*(원|개|번|명|시|분|일|월|등|위)"),
                Regex("(한|두|세|네|다섯|여섯|일곱|여덟|아홉|열)\\s*(개|번|명|시|장|등|주|달)"),
                Regex("[월화수목금토일]요일|오늘|내일|모레|어제|그제|지난\\s*주|다음\\s*주|날짜|기한|마감"),
                Regex("규칙|규정|약관|보상|상금|포상|배지|칭호|판결|판정|심판|배심|가격|값|비용|요금|수수료|참가비"),
                Regex("(^|[^A-Za-z])G([^A-Za-z]|$)"),
            )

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
