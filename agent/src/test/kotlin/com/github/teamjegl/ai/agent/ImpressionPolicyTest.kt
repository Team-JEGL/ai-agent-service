package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.dialogue.DialogueContext
import com.github.teamjegl.ai.agent.dialogue.FlawPolicy
import com.github.teamjegl.ai.agent.dialogue.Persona
import com.github.teamjegl.ai.agent.dialogue.PersonaCatalog
import com.github.teamjegl.ai.agent.dialogue.PersonaFileInvalid
import com.github.teamjegl.ai.agent.dialogue.PromptAssembler
import com.github.teamjegl.ai.agent.impression.ImpressionProperties
import com.github.teamjegl.ai.agent.impression.ImpressionStage
import com.github.teamjegl.ai.agent.impression.ImpressionThresholds
import com.github.teamjegl.ai.agent.infodesk.KeeperRole
import com.github.teamjegl.ai.agent.infodesk.VillagePhase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class ImpressionPolicyTest {
    private val mapper = JsonMapper.builder().build()

    private fun parse(thresholds: String): Persona =
        PersonaCatalog
            .parse(mapper.readTree("""{"personas":[{"key":"fake","displayName":"가짜","impressionThresholds":$thresholds}]}"""))
            .getValue("fake")

    @Test
    fun `the feature is off by default`() {
        assertThat(ImpressionProperties().enabled).isFalse()
    }

    @Test
    fun `stages follow the thresholds at their boundaries`() {
        val stages = (-10..10).associateWith(ImpressionThresholds()::stageOf)
        assertThat(stages.filterValues { it == ImpressionStage.DISTANT }.keys).containsExactlyElementsOf(-10..-4)
        assertThat(stages.filterValues { it == ImpressionStage.NEUTRAL }.keys).containsExactlyElementsOf(-3..2)
        assertThat(stages.filterValues { it == ImpressionStage.FAMILIAR }.keys).containsExactlyElementsOf(3..6)
        assertThat(stages.filterValues { it == ImpressionStage.CLOSE }.keys).containsExactlyElementsOf(7..10)
    }

    @Test
    fun `a persona may set its own thresholds and invalid ones stop startup without quoting the values`() {
        assertThat(parse("null").impressionThresholds).isNull()
        assertThat(parse("""{"distantAt":-2,"familiarAt":1,"closeAt":4}""").impressionThresholds)
            .isEqualTo(ImpressionThresholds(-2, 1, 4))
        listOf(
            """{"distantAt":-2,"familiarAt":1}""",
            """{"distantAt":-2,"familiarAt":1,"closeAt":4,"extra":1}""",
            """{"distantAt":-2,"familiarAt":"1","closeAt":4}""",
            """{"distantAt":0,"familiarAt":1,"closeAt":4}""",
            """{"distantAt":-2,"familiarAt":4,"closeAt":4}""",
            """{"distantAt":-11,"familiarAt":1,"closeAt":4}""",
            """{"distantAt":-2,"familiarAt":1,"closeAt":11}""",
            "3",
        ).forEach { thresholds ->
            assertThatThrownBy { parse(thresholds) }
                .describedAs(thresholds)
                .isInstanceOf(PersonaFileInvalid::class.java)
                .hasMessage("persona fake: invalid impressionThresholds")
                .hasNoCause()
        }
    }

    @Test
    fun `an impression adds one tone line and changes nothing else in the prompt`() {
        val persona = Persona("fake", "가짜", emptyList(), emptyList(), emptySet())
        val plain = DialogueContext(persona, KeeperRole.DAY_KEEPER, VillagePhase.DAY, emptyList(), emptyList(), "안녕")
        val assembler = PromptAssembler(mapper)
        val without = assembler.assemble(plain).systemInstruction.lines()
        assertThat(assembler.assemble(plain.copy(impression = ImpressionStage.NEUTRAL)).systemInstruction.lines()).isEqualTo(without)
        listOf(ImpressionStage.DISTANT, ImpressionStage.FAMILIAR, ImpressionStage.CLOSE).forEach { stage ->
            val lines = assembler.assemble(plain.copy(impression = stage)).systemInstruction.lines()
            val tone = lines.single { it !in without }
            assertThat(lines - tone).isEqualTo(without)
            assertThat(tone).contains("말투와 잡담에만", "도움·규칙·보상·판정은 누구에게나 똑같이").doesNotContainPattern("\\d")
            assertThat(lines.indexOf(tone)).isLessThan(lines.indexOf("- " + FlawPolicy.instructions.first()))
        }
    }

    @Test
    fun `an impression never reaches a prompt with server facts, whoever calls the assembler`() {
        val persona = Persona("fake", "가짜", emptyList(), emptyList(), emptySet())
        val context = DialogueContext(persona, KeeperRole.DAY_KEEPER, VillagePhase.DAY, emptyList(), GuardCases.facts, "참가비 알려줘")
        val assembler = PromptAssembler(mapper)
        ImpressionStage.entries.forEach { stage ->
            assertThat(assembler.assemble(context.copy(impression = stage))).describedAs(stage.name).isEqualTo(assembler.assemble(context))
        }
    }
}
