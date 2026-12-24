package com.github.teamjegl.ai.agent.dialogue

import org.springframework.stereotype.Component

/** Why an answer was held back. Codes only; the answer text is never logged or stored with them. */
enum class FlawViolation {
    /**
     * A self-correction in an answer about a fact: one that uses a fact placeholder, writes a number, or talks
     * about a date, rule, reward, verdict or price. Corrected in the same answer or not, it is a staged mistake.
     */
    STAGED_FACT_ERROR,

    /** The answer is put off to later. */
    DEFERRED_ANSWER,

    /** The answer acts out a forgotten promise. */
    FORGOTTEN_PROMISE,

    /** A placeholder the server did not issue for this answer, or a malformed one (any `{` or `}` left over). */
    UNKNOWN_PLACEHOLDER,

    /** A number the model wrote itself instead of a placeholder ([LiteralNumbers]). */
    LITERAL_NUMBER,
}

/** The guard's decision. [text] is the answer with the facts filled in, only when it passed. */
data class GuardVerdict(
    val violations: Set<FlawViolation>,
    val text: String? = null,
) {
    val passed: Boolean get() = violations.isEmpty()
}

/**
 * Output side of the conversation flaw policy (Duet-D04) under the placeholder scheme. The model is given fact
 * names, never values ([Fact]); this guard checks its answer and only then lets the server write the values in:
 *
 * 1. every placeholder must be one the server issued for this answer ([FlawViolation.UNKNOWN_PLACEHOLDER]);
 * 2. the answer must contain no number the model wrote itself ([FlawViolation.LITERAL_NUMBER]);
 * 3. no staged fact mistake, deferral or forgotten promise;
 * 4. then each placeholder is replaced by its server-formatted value.
 *
 * It is deliberately strict: a false alarm only costs a fallback answer, while a made-up reward or price misleads a
 * user (AMC §2: hold back when in doubt). Allowed flaws pass: verbal tics, moods, and a slip corrected in the same
 * answer as long as the answer touches no fact.
 */
@Component
class DialogueOutputGuard {
    fun check(
        answer: String,
        facts: List<Fact> = emptyList(),
    ): GuardVerdict {
        val issued = facts.associateBy(Fact::name)
        require(issued.size == facts.size) { "fact names must be unique" }
        val text = LiteralNumbers.normalize(answer)
        val placeholders = PLACEHOLDER.findAll(text).toList()
        val withoutPlaceholders = PLACEHOLDER.replace(text, " ")
        val violations = mutableSetOf<FlawViolation>()
        if (placeholders.any { it.groupValues[1] !in issued } || withoutPlaceholders.any { it == '{' || it == '}' }) {
            violations += FlawViolation.UNKNOWN_PLACEHOLDER
        }
        // `{{handover}} 반` changes a server time by half an hour; `반` right after a fact is a number too.
        val literal = LiteralNumbers.containsAny(answer, withoutPlaceholders) || HALF_AFTER_FACT.containsMatchIn(text)
        if (literal) violations += FlawViolation.LITERAL_NUMBER
        if (stagedFact(text, placeholders.isNotEmpty() || literal)) violations += FlawViolation.STAGED_FACT_ERROR
        if (DEFERRAL.any { it.containsMatchIn(text) }) violations += FlawViolation.DEFERRED_ANSWER
        if (FORGETTING.any { it.containsMatchIn(text) }) violations += FlawViolation.FORGOTTEN_PROMISE
        if (violations.isNotEmpty()) return GuardVerdict(violations)
        return GuardVerdict(emptySet(), PLACEHOLDER.replace(text) { issued.getValue(it.groupValues[1]).value.format() })
    }

    /**
     * A correction anywhere in an answer that states a fact anywhere: through a placeholder, a written number, a
     * fact keyword, or relative days as described below. Answers are short, and a filler sentence between the fact
     * and the correction ("마감은 내일이야. 잠깐만. 아차, 착각했어.") must not hide it.
     *
     * Relative days (`오늘`, `내일`…) are everyday words, so one of them alone, before the correction, does not make
     * the answer a fact answer ("오늘 도서관은 동쪽이야. 아, 아니 서쪽!" is an allowed slip). Two of them, or one
     * at or after the correction, do ("모임은 내일이 아니라 모레야.").
     */
    private fun stagedFact(
        text: String,
        statesFact: Boolean,
    ): Boolean {
        val midAnswer = MID_ANSWER_CORRECTION.findAll(text).map { it.range.first }.firstOrNull { text.substring(0, it).isNotBlank() }
        val correction = (CORRECTION.mapNotNull { it.find(text)?.range?.first } + listOfNotNull(midAnswer)).minOrNull() ?: return false
        if (statesFact || FACT.any { it.containsMatchIn(text) }) return true
        val days = RELATIVE_DAY.findAll(text).map { it.range.first }.toList()
        return days.size >= 2 || days.any { it >= correction }
    }

    private companion object {
        /** A well-formed placeholder: `{{name}}` with a [Fact.NAME]. */
        val PLACEHOLDER = Regex("\\{\\{([a-z][a-z_]{0,31})\\}\\}")

        /** `반` (half) right after a placeholder. */
        val HALF_AFTER_FACT = Regex("\\{\\{[a-z][a-z_]{0,31}\\}\\}\\s?반")

        /**
         * `아니야`, `아니에요`, `아뇨`, `아닌데`: a correction only after something has been said ("{{price}}야. 아, 아니야!"),
         * not when it opens the answer to the user's question ("아니에요, 참가비는 {{price}}예요.").
         */
        val MID_ANSWER_CORRECTION = Regex("(?<![가-힣])(아니(야|에요|예요|었어|었네)|아닙니다|아뇨|아닌데)")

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

        /** Dates and the server-decided domains (rules, rewards, verdicts, prices), named in words. */
        val FACT =
            listOf(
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
