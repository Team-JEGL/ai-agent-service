package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.dialogue.DialogueOutputGuard
import com.github.teamjegl.ai.agent.dialogue.PersonaCatalog
import com.github.teamjegl.ai.agent.dialogue.PromptAssembler
import com.github.teamjegl.ai.agent.gateway.InferenceCall
import com.github.teamjegl.ai.agent.gateway.InferenceResult
import com.github.teamjegl.ai.agent.impression.ImpressionService
import com.github.teamjegl.ai.agent.impression.ImpressionSignal
import com.github.teamjegl.ai.agent.infodesk.DialogueModel
import com.github.teamjegl.ai.agent.infodesk.HandoffMemoService
import com.github.teamjegl.ai.agent.infodesk.InfoDeskProperties
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReply
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReplyService
import com.github.teamjegl.ai.agent.infodesk.KeeperRole
import com.github.teamjegl.ai.agent.infodesk.VillageClock
import com.github.teamjegl.ai.agent.lifecycle.Agent
import com.github.teamjegl.ai.agent.lifecycle.AgentStatus
import com.github.teamjegl.ai.agent.lifecycle.AgentStore
import com.github.teamjegl.ai.agent.lifecycle.KillSwitch
import com.github.teamjegl.ai.agent.task.Task
import com.github.teamjegl.ai.agent.task.TaskService
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** DB-free unit tests for TaskService.requireRunnable and InfoDeskReplyService stop-check ordering. */
class InfoDeskReplyOrderTest {
    private val ids = UuidV7Generator()
    private val mapper = JsonMapper.builder().build()
    private val dayAgent = ids.next()
    private val nightAgent = ids.next()
    private val user = ids.next()
    private val now = Instant.parse("2026-12-24T03:00:00Z") // 12:00 KST (DAY_KEEPER)

    @Test
    fun `requireRunnable enforces active status, activity period, and kill switches`() {
        val agents = mock(AgentStore::class.java)
        val clock = TestClock(now)
        val service = TaskService(mock(JdbcClient::class.java), agents, properties(), clock)
        val activeAgent = sampleAgent()
        val offSwitch = KillSwitch(engaged = false, reasonCode = null, generation = 0, changedBy = null, changedAt = null)
        val onSwitch = KillSwitch(engaged = true, reasonCode = "INCIDENT", generation = 1, changedBy = ids.next(), changedAt = now)

        `when`(agents.find(dayAgent)).thenReturn(activeAgent)
        `when`(agents.globalKillSwitch()).thenReturn(offSwitch)
        service.requireRunnable(dayAgent)

        // Unknown agent -> 404 RESOURCE_NOT_FOUND
        val unknown = ids.next()
        `when`(agents.find(unknown)).thenReturn(null)
        assertThatThrownBy { service.requireRunnable(unknown) }
            .isInstanceOfSatisfying(ProblemException::class.java) {
                assertThat(it.status).isEqualTo(404)
                assertThat(it.code).isEqualTo("RESOURCE_NOT_FOUND")
            }

        // Global kill switch -> 409 AI_TASK_NOT_PERMITTED
        `when`(agents.globalKillSwitch()).thenReturn(onSwitch)
        assertNotPermitted { service.requireRunnable(dayAgent) }

        // Agent kill switch -> 409 AI_TASK_NOT_PERMITTED
        `when`(agents.globalKillSwitch()).thenReturn(offSwitch)
        `when`(agents.find(dayAgent)).thenReturn(activeAgent.copy(killSwitchEngaged = true))
        assertNotPermitted { service.requireRunnable(dayAgent) }

        // Offline status -> 409 AI_TASK_NOT_PERMITTED
        `when`(agents.find(dayAgent)).thenReturn(activeAgent.copy(status = AgentStatus.OFFLINE))
        assertNotPermitted { service.requireRunnable(dayAgent) }

        // Before activeFrom or at/after activeUntil -> 409 AI_TASK_NOT_PERMITTED
        `when`(agents.find(dayAgent)).thenReturn(activeAgent)
        clock.now = activeAgent.activeFrom.minusSeconds(1)
        assertNotPermitted { service.requireRunnable(dayAgent) }
        clock.now = activeAgent.activeUntil
        assertNotPermitted { service.requireRunnable(dayAgent) }
    }

    @Test
    fun `pre-inference stop check runs before reading impressions, memos, tasks or calling the model`() {
        val tasks = mock(TaskService::class.java)
        val impressions = mock(ImpressionService::class.java)
        val memos = mock(HandoffMemoService::class.java)
        val modelCalls = mutableListOf<InferenceCall>()
        val desk =
            replyService(
                tasks,
                impressions,
                memos,
                DialogueModel {
                    modelCalls += it
                    completed("ok")
                },
            )

        doThrow(ProblemException(409, "AI_TASK_NOT_PERMITTED")).`when`(tasks).requireRunnable(dayAgent)

        assertNotPermitted { desk.reply(user, "안녕하세요") }
        verify(tasks, times(1)).requireRunnable(dayAgent)
        verify(tasks, never()).open(dayAgent, InfoDeskReplyService.FEATURE)
        verifyNoInteractions(impressions, memos)
        assertThat(modelCalls).isEmpty()
    }

    @Test
    fun `normal reply checks runnability before reading context and again immediately after inference`() {
        val tasks = mock(TaskService::class.java)
        val impressions = mock(ImpressionService::class.java)
        val memos = mock(HandoffMemoService::class.java)
        val events = mutableListOf<String>()
        val task = Task(ids.next(), dayAgent, InfoDeskReplyService.FEATURE, now, now + Duration.ofMinutes(5))
        Mockito.doAnswer { events += "requireRunnable" }.`when`(tasks).requireRunnable(dayAgent)
        `when`(impressions.toneStage(user, dayAgent)).thenAnswer {
            events += "toneStage"
            null
        }
        `when`(memos.deliver(user, dayAgent, now)).thenAnswer {
            events += "deliver"
            emptyList<Any>()
        }
        `when`(tasks.open(dayAgent, InfoDeskReplyService.FEATURE)).thenAnswer {
            events += "open"
            task
        }
        Mockito.doAnswer { events += "record" }.`when`(impressions).record(user, dayAgent, ImpressionSignal.TALKED)
        val desk =
            replyService(
                tasks,
                impressions,
                memos,
                DialogueModel {
                    events += "infer"
                    completed("안녕하세요!")
                },
            )

        val reply = desk.reply(user, "안녕하세요")
        assertThat(reply).isInstanceOf(InfoDeskReply.Answered::class.java)
        assertThat(events).containsExactly("requireRunnable", "toneStage", "deliver", "open", "infer", "requireRunnable", "record")
        val order = inOrder(tasks, impressions, memos)
        order.verify(tasks).requireRunnable(dayAgent)
        order.verify(impressions).toneStage(user, dayAgent)
        order.verify(memos).deliver(user, dayAgent, now)
        order.verify(tasks).open(dayAgent, InfoDeskReplyService.FEATURE)
        order.verify(tasks).requireRunnable(dayAgent)
        order.verify(impressions).record(user, dayAgent, ImpressionSignal.TALKED)
    }

    @Test
    fun `post-inference stop check suppresses answered, held and failed results and skips impression recording`() {
        val outcomes =
            listOf(
                completed("안녕하세요!"),
                completed("그건 나중에 알려 줄게."),
                InferenceResult.Failed(503, "UPSTREAM_UNAVAILABLE"),
                InferenceResult.InProgress,
                InferenceResult.Unconfirmed(504),
            )
        outcomes.forEach { outcome ->
            val tasks = mock(TaskService::class.java)
            val impressions = mock(ImpressionService::class.java)
            val memos = mock(HandoffMemoService::class.java)
            val task = Task(ids.next(), dayAgent, InfoDeskReplyService.FEATURE, now, now + Duration.ofMinutes(5))
            doNothing()
                .doThrow(ProblemException(409, "AI_TASK_NOT_PERMITTED"))
                .`when`(tasks)
                .requireRunnable(dayAgent)
            `when`(impressions.toneStage(user, dayAgent)).thenReturn(null)
            `when`(memos.deliver(user, dayAgent, now)).thenReturn(emptyList())
            `when`(tasks.open(dayAgent, InfoDeskReplyService.FEATURE)).thenReturn(task)
            val desk = replyService(tasks, impressions, memos, DialogueModel { outcome })

            assertNotPermitted { desk.reply(user, "질문") }
            verify(tasks, times(2)).requireRunnable(dayAgent)
            verify(impressions, never()).record(user, dayAgent, ImpressionSignal.TALKED)
        }
    }

    @Test
    fun `validation and unstaffed errors keep their status codes before the stop check`() {
        val tasks = mock(TaskService::class.java)
        val impressions = mock(ImpressionService::class.java)
        val memos = mock(HandoffMemoService::class.java)
        val staffedDesk = replyService(tasks, impressions, memos, DialogueModel { completed("ok") })
        assertThatThrownBy { staffedDesk.reply(user, " ") }
            .isInstanceOfSatisfying(ProblemException::class.java) {
                assertThat(it.status).isEqualTo(400)
                assertThat(it.code).isEqualTo("VALIDATION_FAILED")
            }
        assertThatThrownBy { staffedDesk.reply(user, "가".repeat(8001)) }
            .isInstanceOfSatisfying(ProblemException::class.java) {
                assertThat(it.status).isEqualTo(400)
                assertThat(it.code).isEqualTo("VALIDATION_FAILED")
            }
        verifyNoInteractions(tasks, impressions, memos)

        val unstaffedDesk = replyService(tasks, impressions, memos, DialogueModel { completed("ok") }, staffed = false)
        assertThatThrownBy { unstaffedDesk.reply(user, "안녕하세요") }
            .isInstanceOfSatisfying(ProblemException::class.java) {
                assertThat(it.status).isEqualTo(503)
                assertThat(it.code).isEqualTo("AI_INFO_DESK_UNSTAFFED")
            }
        verifyNoInteractions(tasks, impressions, memos)
    }

    @Test
    fun `missing persona for an assigned keeper stays 503 even when stopped`() {
        val tasks = mock(TaskService::class.java)
        val impressions = mock(ImpressionService::class.java)
        val memos = mock(HandoffMemoService::class.java)
        val modelCalls = mutableListOf<InferenceCall>()
        doThrow(ProblemException(409, "AI_TASK_NOT_PERMITTED")).`when`(tasks).requireRunnable(dayAgent)
        val desk =
            replyService(
                tasks,
                impressions,
                memos,
                DialogueModel {
                    modelCalls += it
                    completed("ok")
                },
                staffed = true,
                withPersonas = false,
            )

        assertThatThrownBy { desk.reply(user, "안녕하세요") }
            .isInstanceOfSatisfying(ProblemException::class.java) {
                assertThat(it.status).isEqualTo(503)
                assertThat(it.code).isEqualTo("AI_INFO_DESK_UNSTAFFED")
            }
        verifyNoInteractions(tasks, impressions, memos)
        assertThat(modelCalls).isEmpty()
    }

    private fun replyService(
        tasks: TaskService,
        impressions: ImpressionService,
        memos: HandoffMemoService,
        model: DialogueModel,
        staffed: Boolean = true,
        withPersonas: Boolean = staffed,
    ): InfoDeskReplyService {
        val props = properties(staffed, withPersonas)
        return InfoDeskReplyService(
            properties = props,
            villageClock = VillageClock(props),
            personas = PersonaCatalog(props, mapper),
            memos = memos,
            impressions = impressions,
            tasks = tasks,
            assembler = PromptAssembler(mapper),
            guard = DialogueOutputGuard(),
            model = model,
            clock = TestClock(now),
        )
    }

    private fun properties(
        staffed: Boolean = true,
        withPersonas: Boolean = staffed,
    ): AgentProperties {
        val keepers =
            if (staffed) {
                mapOf(
                    KeeperRole.DAY_KEEPER to InfoDeskProperties.Keeper(dayAgent, "fake-day"),
                    KeeperRole.NIGHT_KEEPER to InfoDeskProperties.Keeper(nightAgent, "fake-night"),
                )
            } else {
                emptyMap()
            }
        return AgentProperties(
            security = AgentProperties.Security(issuer = "https://issuer.invalid"),
            infoDesk =
                InfoDeskProperties(
                    keepers = keepers,
                    personasPath = if (withPersonas) InfoDeskFixtures.personaFile else "",
                ),
        )
    }

    private fun sampleAgent() =
        Agent(
            id = dayAgent,
            userId = ids.next(),
            configVersion = 1,
            status = AgentStatus.ACTIVE,
            activeFrom = Instant.parse("2026-01-01T00:00:00Z"),
            activeUntil = Instant.parse("2028-01-01T00:00:00Z"),
            killSwitchEngaged = false,
            killSwitchReason = null,
            killSwitchGeneration = 0,
            version = 1,
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
            updatedAt = Instant.parse("2026-01-01T00:00:00Z"),
        )

    private fun completed(output: String) = InferenceResult.Completed(UUID.randomUUID(), output, JsonNodeFactory.instance.objectNode())

    private fun assertNotPermitted(action: () -> Unit) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ProblemException::class.java) {
            assertThat(it.status).isEqualTo(409)
            assertThat(it.code).isEqualTo("AI_TASK_NOT_PERMITTED")
        }
    }
}
