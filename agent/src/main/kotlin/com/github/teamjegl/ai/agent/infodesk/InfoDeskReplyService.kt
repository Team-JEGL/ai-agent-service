package com.github.teamjegl.ai.agent.infodesk

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.agent.dialogue.DialogueContext
import com.github.teamjegl.ai.agent.dialogue.DialogueOutputGuard
import com.github.teamjegl.ai.agent.dialogue.FlawViolation
import com.github.teamjegl.ai.agent.dialogue.PersonaCatalog
import com.github.teamjegl.ai.agent.dialogue.PromptAssembler
import com.github.teamjegl.ai.agent.gateway.GatewayInferenceClient
import com.github.teamjegl.ai.agent.gateway.InferenceCall
import com.github.teamjegl.ai.agent.gateway.InferenceResult
import com.github.teamjegl.ai.agent.task.TaskService
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.time.Clock
import java.util.UUID

/** The model behind an info desk answer. Backed by the Gateway client (Mock only, D-V41-21); replaced in tests. */
fun interface DialogueModel {
    fun infer(call: InferenceCall): InferenceResult
}

@Component
class GatewayDialogueModel(
    private val client: GatewayInferenceClient,
) : DialogueModel {
    override fun infer(call: InferenceCall): InferenceResult = client.infer(call)
}

sealed interface InfoDeskReply {
    val role: KeeperRole
    val phase: VillagePhase

    data class Answered(
        override val role: KeeperRole,
        override val phase: VillagePhase,
        val text: String,
    ) : InfoDeskReply

    /** The answer broke the flaw policy (Duet-D04) and was not shown. */
    data class Held(
        override val role: KeeperRole,
        override val phase: VillagePhase,
        val violations: Set<FlawViolation>,
    ) : InfoDeskReply

    /** The model did not produce a confirmed answer. */
    data class Failed(
        override val role: KeeperRole,
        override val phase: VillagePhase,
        val result: InferenceResult,
    ) : InfoDeskReply
}

/**
 * One info desk answer: the keeper on duty at the village clock's current shift (Duet-D75) answers in its persona,
 * with the handoff memos the user agreed to, and the answer passes the conversation flaw guard (Duet-D04) before it
 * is returned.
 */
@Service
class InfoDeskReplyService(
    private val properties: AgentProperties,
    private val villageClock: VillageClock,
    private val personas: PersonaCatalog,
    private val memos: HandoffMemoService,
    private val tasks: TaskService,
    private val assembler: PromptAssembler,
    private val guard: DialogueOutputGuard,
    private val model: DialogueModel,
    private val clock: Clock,
) {
    private val ids = UuidV7Generator()

    /**
     * [facts] are the server-decided values the answer may state, as the caller has them (`2026-12-24`, `19:00`,
     * `1,000G`). The guard splits each into its numbers and every number in the answer must be one of those, so an
     * answer that states a fact exactly passes while one that invents or misstates a number, date, reward or price
     * is held (Duet-D04).
     */
    fun reply(
        userId: UUID,
        message: String,
        facts: Map<String, String> = emptyMap(),
    ): InfoDeskReply {
        val settings = properties.infoDesk
        val length = message.codePointCount(0, message.length)
        if (message.isBlank() || length > settings.maxMessageLength) {
            throw ProblemException(400, Problems.VALIDATION_FAILED, listOf(FieldError("/message", "INVALID_FORMAT")))
        }
        val now = clock.instant()
        val shift = villageClock.shiftAt(now)
        val keeper = settings.keepers[shift.role] ?: throw unstaffed()
        val persona = personas.find(keeper.personaKey) ?: throw unstaffed()
        val context =
            DialogueContext(persona, shift.role, shift.phase.phase, memos.deliver(userId, keeper.agentId, now), facts, message)
        val input = assembler.assemble(context)
        if (input.length > MAX_INPUT) {
            throw ProblemException(400, Problems.VALIDATION_FAILED, listOf(FieldError("/message", "TOO_LONG")))
        }
        val task = tasks.open(keeper.agentId, FEATURE)
        val result = model.infer(InferenceCall(task.id, FEATURE, settings.modelId, input, ids.next(), task.deadline))
        if (result !is InferenceResult.Completed) return InfoDeskReply.Failed(shift.role, shift.phase.phase, result)
        val verdict = guard.check(result.output, facts.values.toSet())
        return if (verdict.passed) {
            InfoDeskReply.Answered(shift.role, shift.phase.phase, result.output)
        } else {
            InfoDeskReply.Held(shift.role, shift.phase.phase, verdict.violations)
        }
    }

    private fun unstaffed() = ProblemException(503, "AI_INFO_DESK_UNSTAFFED")

    companion object {
        const val FEATURE = "info-desk.reply"

        /** The Gateway's input limit (createAiInference). */
        const val MAX_INPUT = 4096
    }
}
