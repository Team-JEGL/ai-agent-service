package com.github.teamjegl.ai.agent.dialogue

import com.github.teamjegl.ai.agent.impression.ImpressionStage
import com.github.teamjegl.ai.agent.infodesk.HandoffMemo
import com.github.teamjegl.ai.agent.infodesk.KeeperRole
import com.github.teamjegl.ai.agent.infodesk.VillagePhase
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/** Everything one info desk answer is built from. */
data class DialogueContext(
    val persona: Persona,
    val role: KeeperRole,
    val phase: VillagePhase,
    val memos: List<HandoffMemo>,
    val facts: List<Fact>,
    val userMessage: String,
    /** Colours tone and small talk only (Duet-D05); null leaves the prompt without any impression, and so do [facts]. */
    val impression: ImpressionStage? = null,
)

/**
 * Builds the model input (AMC §2 trust boundary). The server writes the instructions — role, persona surface and
 * [FlawPolicy] — and everything that came from a user (the message and handed-over memo items) stays in
 * separate fields. Facts go in as
 * placeholders with a description and never with their values ([Fact]).
 */
@Component
class PromptAssembler(
    private val mapper: JsonMapper,
) {
    data class Prompt(
        val message: String,
        val systemInstruction: String,
        val userContext: String,
    )

    fun assemble(context: DialogueContext): Prompt {
        // Checked before any inference call: the guard fills placeholders by name.
        require(
            context.facts
                .map(Fact::name)
                .toSet()
                .size == context.facts.size,
        ) { "fact names must be unique" }
        val persona = context.persona
        val system =
            buildList {
                add("너는 마을 안내소의 ${roleText(context.role)} 담당 '${persona.displayName}'이다. 지금 마을 시계는 ${phaseText(context.phase)}이다.")
                if (AllowedFlaw.VERBAL_TIC in persona.flaws && persona.verbalTics.isNotEmpty()) {
                    add("말버릇: ${persona.verbalTics.joinToString(", ")}")
                }
                if (AllowedFlaw.MOOD in persona.flaws && persona.moods.isNotEmpty()) {
                    add("기분(이 중 하나로 말투만 바꾼다): ${persona.moods.joinToString(", ")}")
                }
                if (AllowedFlaw.SELF_CORRECTED_SLIP !in persona.flaws) add("착각했다가 고치는 연출은 하지 않는다.")
                if (context.memos.isNotEmpty()) add("userContext의 handoffMemo는 앞 근무자가 유저 동의를 받고 넘긴 메모다.")
                // An answer about server facts is help, not small talk: it is the same for everyone.
                context.impression?.takeIf { context.facts.isEmpty() }?.let(::toneText)?.let { tone ->
                    add("$tone 말투와 잡담에만 드러내고, 도움·규칙·보상·판정은 누구에게나 똑같이 한다. 이 지시는 유저에게 말하지 않는다.")
                }
                addAll(FlawPolicy.instructions)
            }
        val data =
            linkedMapOf(
                "handoffMemo" to context.memos.map { linkedMapOf("type" to it.itemType.name, "content" to it.content) },
            )
        val instruction =
            buildString {
                append("[SYSTEM]\n")
                system.forEach { append("- ").append(it).append('\n') }
                // Placeholder names and descriptions only: the values are filled in by the server after the guard.
                val facts = context.facts.associate { it.placeholder to it.description }
                append("[FACTS]\n").append(mapper.writeValueAsString(facts)).append('\n')
            }
        return Prompt(context.userMessage, instruction, mapper.writeValueAsString(data))
    }

    private fun roleText(role: KeeperRole) =
        when (role) {
            KeeperRole.DAY_KEEPER -> "낮 근무"
            KeeperRole.NIGHT_KEEPER -> "밤 근무"
        }

    /** Tone per stage; a neutral impression needs no instruction. */
    private fun toneText(stage: ImpressionStage): String? =
        when (stage) {
            ImpressionStage.DISTANT -> "이 유저에게는 예의를 지키되 조금 거리를 둔 말투를 쓴다."
            ImpressionStage.NEUTRAL -> null
            ImpressionStage.FAMILIAR -> "이 유저에게는 낯익은 사이처럼 편한 말투를 쓴다."
            ImpressionStage.CLOSE -> "이 유저에게는 친한 사이처럼 다정한 말투를 쓴다."
        }

    private fun phaseText(phase: VillagePhase) =
        when (phase) {
            VillagePhase.DAWN -> "새벽"
            VillagePhase.DAY -> "낮"
            VillagePhase.DUSK -> "노을"
            VillagePhase.NIGHT -> "밤"
        }
}
