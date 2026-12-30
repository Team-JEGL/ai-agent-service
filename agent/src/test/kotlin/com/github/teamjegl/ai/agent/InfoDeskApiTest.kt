package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.InfoDeskFixtures.dayAgent
import com.github.teamjegl.ai.agent.InfoDeskFixtures.kst
import com.github.teamjegl.ai.agent.InfoDeskFixtures.nightAgent
import com.github.teamjegl.ai.agent.dialogue.FlawViolation
import com.github.teamjegl.ai.agent.gateway.InferenceResult
import com.github.teamjegl.ai.agent.infodesk.HandoffItem
import com.github.teamjegl.ai.agent.infodesk.HandoffItemType
import com.github.teamjegl.ai.agent.infodesk.HandoffMemoService
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReply
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReplyService
import com.github.teamjegl.ai.agent.infodesk.KeeperRole
import com.github.teamjegl.ai.agent.infodesk.VillagePhase
import com.github.teamjegl.ai.agent.lifecycle.AgentStore
import com.github.teamjegl.ai.agent.lifecycle.KillSwitchService
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestIssuer
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.util.UUID

/** Info desk with the handoff memo switched on (as it would be once Q-14 is decided), fake keepers only. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AgentTestBeans::class, InfoDeskTestBeans::class)
class InfoDeskApiTest
    @Autowired
    constructor(
        private val memos: HandoffMemoService,
        private val desk: InfoDeskReplyService,
        private val model: RecordingModel,
        private val killSwitches: KillSwitchService,
        private val agents: AgentStore,
        private val clock: TestClock,
        private val db: JdbcClient,
        mapper: ObjectMapper,
        @LocalServerPort port: Int,
    ) {
        private val ids = UuidV7Generator()
        private val http = InfoDeskHttp(port, mapper)
        private val user = ids.next()
        private val reader = TestIssuer.user(user, "ai.info-desk:read", "ai-agent-service")
        private val writer = TestIssuer.user(user, "ai.info-desk.handoff:write", "ai-agent-service")

        @BeforeEach
        fun setUp() {
            InfoDeskFixtures.ensureKeepers()
            InfoDeskFixtures.resetSwitches(killSwitches, agents)
            clock.now = kst("12:00")
            model.reset()
        }

        @AfterEach
        fun tearDown() {
            model.reset()
            InfoDeskFixtures.resetSwitches(killSwitches, agents)
        }

        @Test
        fun `shift shows the KST phase and the keeper on duty`() {
            val dayResponse = http.send("GET", "/api/v1/ai/info-desk/shift", reader)
            assertThat(ApiContract.errors("InfoDeskShift", dayResponse.body())).isEmpty()
            assertThat(ApiContract.errors("InfoDeskShift", """{"phase":"NOON"}""")).isNotEmpty()
            val day = http.json(dayResponse)
            assertThat(day["phase"].asString()).isEqualTo("DAY")
            assertThat(day["keeperRole"].asString()).isEqualTo("DAY_KEEPER")
            assertThat(day["keeperUserId"].asString()).isEqualTo(InfoDeskFixtures.dayUser.toString())
            assertThat(day["shiftStartsAt"].asString()).isEqualTo("2026-12-23T22:00:00Z")
            assertThat(day["shiftEndsAt"].asString()).isEqualTo("2026-12-24T10:00:00Z")
            assertThat(day["timeZone"].asString()).isEqualTo("Asia/Seoul")

            clock.now = kst("06:30")
            val dawn = http.json(http.send("GET", "/api/v1/ai/info-desk/shift", reader))
            assertThat(dawn["phase"].asString()).isEqualTo("DAWN")
            assertThat(dawn["keeperRole"].asString()).isEqualTo("NIGHT_KEEPER")
            assertThat(dawn["keeperUserId"].asString()).isEqualTo(InfoDeskFixtures.nightUser.toString())
            assertThat(dawn["phaseEndsAt"].asString()).isEqualTo("2026-12-23T22:00:00Z")
        }

        @Test
        fun `info desk routes need a user token with the right scope`() {
            http.assertProblem(http.send("GET", "/api/v1/ai/info-desk/shift", null), 401, "AUTH_UNAUTHENTICATED")
            http.assertProblem(http.send("GET", "/api/v1/ai/info-desk/shift", writer), 403, "AUTH_INSUFFICIENT_SCOPE")
            val service = TestIssuer.service("web-bff", "ai.info-desk:read", "ai-agent-service")
            http.assertProblem(http.send("GET", "/api/v1/ai/info-desk/shift", service), 403, "AUTH_FORBIDDEN")
            val body = """{"itemTypes":["PREFERRED_NAME"]}"""
            http.assertProblem(http.send("PUT", "/api/v1/ai/info-desk/handoff-consent", reader, body), 403, "AUTH_INSUFFICIENT_SCOPE")
            http.assertProblem(http.send("DELETE", "/api/v1/ai/info-desk/handoff-memos", reader), 403, "AUTH_INSUFFICIENT_SCOPE")
            http.assertProblem(http.send("POST", "/api/v1/ai/info-desk/handoff-consent", writer, body), 403, "AUTH_FORBIDDEN")
        }

        @Test
        fun `consent input is validated`() {
            listOf(
                """{"itemTypes":[]}""" to "/itemTypes:INVALID_FORMAT",
                """{}""" to "/itemTypes:REQUIRED",
                """{"itemTypes":["PREFERRED_NAME","UNKNOWN_TYPE"]}""" to "/itemTypes/1:INVALID_VALUE",
                """{"itemTypes":["OPEN_REQUEST","OPEN_REQUEST"]}""" to "/itemTypes:DUPLICATE",
                """{"itemTypes":["OPEN_REQUEST"],"retention":"forever"}""" to "/retention:UNKNOWN_FIELD",
            ).forEach { (body, expected) ->
                val response = http.send("PUT", "/api/v1/ai/info-desk/handoff-consent", writer, body)
                http.assertProblem(response, 400, "VALIDATION_FAILED")
                val error = http.json(response)["errors"][0]
                assertThat(error["pointer"].asString() + ":" + error["code"].asString()).isEqualTo(expected)
            }
            assertThat(memos.consent(user)).isNull()
        }

        @Test
        fun `only agreed items are handed to the next shift and delivered to that keeper only`() {
            val initialResponse = http.send("GET", "/api/v1/ai/info-desk/handoff-consent", reader)
            assertThat(ApiContract.errors("HandoffConsent", initialResponse.body())).isEmpty()
            val initial = http.json(initialResponse)
            assertThat(initial["featureEnabled"].asBoolean()).isTrue()
            assertThat(initial["consented"].asBoolean()).isFalse()
            // No consent, nothing stored.
            assertThatThrownBy { memos.handOver(user, dayAgent, listOf(HandoffItem(HandoffItemType.PREFERRED_NAME, "테스트 손님"))) }
                .isInstanceOfSatisfying(ProblemException::class.java) { assertThat(it.code).isEqualTo("AI_HANDOFF_NOT_CONSENTED") }

            val agreed =
                http.send(
                    "PUT",
                    "/api/v1/ai/info-desk/handoff-consent",
                    writer,
                    """{"itemTypes":["PREFERRED_NAME","OPEN_REQUEST"]}""",
                )
            assertThat(agreed.statusCode()).isEqualTo(200)
            assertThat(ApiContract.errors("HandoffConsent", agreed.body())).isEmpty()
            assertThat(texts(http.json(agreed)["itemTypes"])).containsExactly("OPEN_REQUEST", "PREFERRED_NAME")

            // A type the user did not agree to is refused as a whole.
            val withExtra =
                listOf(
                    HandoffItem(HandoffItemType.PREFERRED_NAME, "테스트 손님"),
                    HandoffItem(HandoffItemType.GUIDE_PROGRESS, "가짜 안내 2단계"),
                )
            assertThatThrownBy { memos.handOver(user, dayAgent, withExtra) }
                .isInstanceOfSatisfying(ProblemException::class.java) { assertThat(it.code).isEqualTo("AI_HANDOFF_NOT_CONSENTED") }
            // Only the keeper on duty can hand over.
            assertThatThrownBy { memos.handOver(user, nightAgent, withExtra.take(1)) }
                .isInstanceOfSatisfying(ProblemException::class.java) { assertThat(it.code).isEqualTo("AI_HANDOFF_SOURCE_NOT_ON_DUTY") }
            listOf(
                listOf(),
                listOf(HandoffItem(HandoffItemType.PREFERRED_NAME, "줄\n바꿈")),
                listOf(HandoffItem(HandoffItemType.OPEN_REQUEST, "가".repeat(201))),
            ).forEach { items ->
                assertThatThrownBy { memos.handOver(user, dayAgent, items) }
                    .isInstanceOfSatisfying(ProblemException::class.java) { assertThat(it.code).isEqualTo("VALIDATION_FAILED") }
            }

            val stored =
                memos.handOver(
                    user,
                    dayAgent,
                    listOf(HandoffItem(HandoffItemType.PREFERRED_NAME, "테스트 손님"), HandoffItem(HandoffItemType.OPEN_REQUEST, "가짜 요청")),
                )
            assertThat(stored).allSatisfy {
                assertThat(it.toRole).isEqualTo(KeeperRole.NIGHT_KEEPER)
                // Valid until the end of the night shift it is handed to.
                assertThat(it.expiresAt).isEqualTo(kst("07:00", "2026-12-25"))
            }
            val ownResponse = http.send("GET", "/api/v1/ai/info-desk/handoff-memos", reader)
            assertThat(ApiContract.errors("HandoffMemoList", ownResponse.body())).isEmpty()
            val own = http.json(ownResponse)["items"]
            assertThat((0 until own.size()).map { own[it]["itemType"].asString() }).containsExactly("OPEN_REQUEST", "PREFERRED_NAME")

            // The day keeper does not get its own memo; the night keeper gets it during the night only.
            assertThat(memos.deliver(user, dayAgent, kst("13:00"))).isEmpty()
            assertThat(memos.deliver(user, nightAgent, kst("13:00"))).isEmpty()
            assertThat(memos.deliver(user, nightAgent, kst("20:00")).map { it.content }).containsExactly("가짜 요청", "테스트 손님")
            assertThat(memos.deliver(user, nightAgent, kst("06:59", "2026-12-25"))).hasSize(2)
            assertThat(memos.deliver(user, nightAgent, kst("07:00", "2026-12-25"))).isEmpty()

            // Expired rows are deleted, not hidden.
            clock.now = kst("07:00", "2026-12-25")
            assertThat(memos.purgeExpired()).isGreaterThanOrEqualTo(2)
            assertThat(rows(user)).isZero()
        }

        @Test
        fun `narrowing consent, deleting memos and withdrawing consent delete at once`() {
            memos.agree(user, setOf(HandoffItemType.PREFERRED_NAME, HandoffItemType.OPEN_REQUEST, HandoffItemType.GUIDE_PROGRESS))
            val all = HandoffItemType.entries.map { HandoffItem(it, "가짜 ${it.ordinal}") }
            memos.handOver(user, dayAgent, all)
            assertThat(rows(user)).isEqualTo(3)

            val narrowed = http.send("PUT", "/api/v1/ai/info-desk/handoff-consent", writer, """{"itemTypes":["GUIDE_PROGRESS"]}""")
            assertThat(narrowed.statusCode()).isEqualTo(200)
            assertThat(rows(user)).isEqualTo(1)
            assertThat(memos.deliver(user, nightAgent, kst("20:00")).map { it.itemType }).containsExactly(HandoffItemType.GUIDE_PROGRESS)

            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-memos", writer).statusCode()).isEqualTo(204)
            assertThat(rows(user)).isZero()
            assertThat(memos.consent(user)).isNotNull()

            memos.handOver(user, dayAgent, listOf(all[2]))
            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-consent", writer).statusCode()).isEqualTo(204)
            assertThat(rows(user)).isZero()
            assertThat(memos.consent(user)).isNull()
            assertThat(http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-consent", reader))["consented"].asBoolean()).isFalse()
            // Withdrawing twice is fine.
            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-consent", writer).statusCode()).isEqualTo(204)
        }

        @Test
        fun `eight thousand code points arrive intact beside the server instructions`() {
            val message = "🌱".repeat(8000)
            desk.reply(user, message)
            assertThat(model.calls.single().input).isEqualTo(message)
            assertThat(model.calls.single().systemInstruction).doesNotContain(message)
        }

        @Test
        fun `the keeper on duty answers with delivered memos and the flaw guard holds bad answers`() {
            memos.agree(user, setOf(HandoffItemType.PREFERRED_NAME))
            memos.handOver(user, dayAgent, listOf(HandoffItem(HandoffItemType.PREFERRED_NAME, "테스트 손님")))

            val dayAnswer = desk.reply(user, "안녕하세요")
            assertThat(dayAnswer).isInstanceOf(InfoDeskReply.Answered::class.java)
            assertThat(dayAnswer.role).isEqualTo(KeeperRole.DAY_KEEPER)
            assertThat(model.calls.single().systemInstruction).contains("테스트 낮지기").doesNotContain("테스트 손님")
            assertThat(model.calls.single().featureKey).isEqualTo("info-desk.reply")
            assertThat(model.calls.single().modelId).isEqualTo("mock:fixture-v1")

            clock.now = kst("20:00")
            val handover = GuardCases.facts.single { it.name == "handover" }
            val nightAnswer = desk.reply(user, "안녕하세요", listOf(handover))
            assertThat(
                nightAnswer,
            ).isEqualTo(InfoDeskReply.Answered(KeeperRole.NIGHT_KEEPER, VillagePhase.NIGHT, "Mock inference completed."))
            // The model is told the placeholder and what it means, never the value.
            assertThat(model.calls.last().userContext).contains("테스트 손님")
            assertThat(model.calls.last().systemInstruction).contains("테스트 밤지기", "\"{{handover}}\":\"아침 교대 시각\"")
            assertThat(model.calls.last().systemInstruction).doesNotContain("7시")

            model.output = "그건 나중에 알려 줄게."
            assertThat((desk.reply(user, "질문") as InfoDeskReply.Held).violations).containsExactly(FlawViolation.DEFERRED_ANSWER)
            model.output = "참가비는 3G야. 아, 아니 5G!"
            assertThat((desk.reply(user, "질문", GuardCases.facts) as InfoDeskReply.Held).violations)
                .containsExactlyInAnyOrder(FlawViolation.STAGED_FACT_ERROR, FlawViolation.LITERAL_NUMBER)

            // The model writes placeholders; the server fills in the verified values.
            model.output = "교대는 {{deadline}}까지 신청하고, 참가비는 {{price}}야. 아침 교대는 {{handover}}!"
            assertThat(desk.reply(user, "질문", GuardCases.facts)).isEqualTo(
                InfoDeskReply.Answered(
                    KeeperRole.NIGHT_KEEPER,
                    VillagePhase.NIGHT,
                    "교대는 2026년 12월 25일 19시 30분까지 신청하고, 참가비는 1,000G야. 아침 교대는 7시!",
                ),
            )
            // A placeholder the server did not issue for this answer is held, even one it issues elsewhere.
            model.output = "참가비는 {{price}}야."
            assertThat((desk.reply(user, "질문", listOf(handover)) as InfoDeskReply.Held).violations)
                .containsExactly(FlawViolation.UNKNOWN_PLACEHOLDER)
            model.output = "보상은 {{bonus}}야."
            assertThat((desk.reply(user, "질문", GuardCases.facts) as InfoDeskReply.Held).violations)
                .containsExactly(FlawViolation.UNKNOWN_PLACEHOLDER)

            // The fake model writes each review bypass itself: every one is held, none is shown.
            GuardCases.bypasses.forEach { output ->
                model.output = output
                val reply = desk.reply(user, "질문", GuardCases.facts)
                assertThat(reply).describedAs(output).isInstanceOf(InfoDeskReply.Held::class.java)
                assertThat((reply as InfoDeskReply.Held).violations).describedAs(output).contains(FlawViolation.LITERAL_NUMBER)
            }

            assertThatThrownBy { desk.reply(user, " ") }.isInstanceOf(ProblemException::class.java)
            assertThatThrownBy { desk.reply(user, "가".repeat(8001)) }.isInstanceOf(ProblemException::class.java)
        }

        @Test
        fun `one user cannot see, delete or receive another user's consent and memos`() {
            val other = ids.next()
            val otherReader = TestIssuer.user(other, "ai.info-desk:read", "ai-agent-service")
            val otherWriter = TestIssuer.user(other, "ai.info-desk.handoff:write", "ai-agent-service")
            memos.agree(user, setOf(HandoffItemType.PREFERRED_NAME))
            memos.handOver(user, dayAgent, listOf(HandoffItem(HandoffItemType.PREFERRED_NAME, "테스트 손님")))

            val otherConsent = http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-consent", otherReader))
            assertThat(otherConsent["consented"].asBoolean()).isFalse()
            assertThat(http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-memos", otherReader))["items"].isEmpty).isTrue()
            assertThat(memos.deliver(other, nightAgent, kst("20:00"))).isEmpty()
            assertThatThrownBy { memos.handOver(other, dayAgent, listOf(HandoffItem(HandoffItemType.PREFERRED_NAME, "가짜"))) }
                .isInstanceOfSatisfying(ProblemException::class.java) { assertThat(it.code).isEqualTo("AI_HANDOFF_NOT_CONSENTED") }

            // The other user's deletions and withdrawal touch only their own rows.
            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-memos", otherWriter).statusCode()).isEqualTo(204)
            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-consent", otherWriter).statusCode()).isEqualTo(204)
            assertThat(rows(user)).isEqualTo(1)
            assertThat(memos.consent(user)?.itemTypes).containsExactly(HandoffItemType.PREFERRED_NAME)
            assertThat(memos.deliver(user, nightAgent, kst("20:00")).map { it.content }).containsExactly("테스트 손님")
            val own = http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-memos", reader))["items"]
            assertThat(own.size()).isEqualTo(1)

            // A replying keeper only ever sees the asking user's memos.
            clock.now = kst("20:00")
            desk.reply(other, "안녕하세요")
            assertThat(model.calls.last().userContext).doesNotContain("테스트 손님")
            desk.reply(user, "안녕하세요")
            assertThat(model.calls.last().userContext).contains("테스트 손님")
        }

        @Test
        fun `a stopped or expired keeper gets no task and no model call while input validation stays 400`() {
            val beforeGlobal = taskRows(dayAgent)
            InfoDeskFixtures.engageGlobal(killSwitches)
            assertThatThrownBy { desk.reply(user, "안녕하세요") }
                .isInstanceOfSatisfying(ProblemException::class.java) {
                    assertThat(it.status).isEqualTo(409)
                    assertThat(it.code).isEqualTo("AI_TASK_NOT_PERMITTED")
                }
            assertThatThrownBy { desk.reply(user, " ") }
                .isInstanceOfSatisfying(ProblemException::class.java) {
                    assertThat(it.status).isEqualTo(400)
                    assertThat(it.code).isEqualTo("VALIDATION_FAILED")
                }
            assertThatThrownBy { desk.reply(user, "가".repeat(8001)) }
                .isInstanceOfSatisfying(ProblemException::class.java) {
                    assertThat(it.status).isEqualTo(400)
                    assertThat(it.code).isEqualTo("VALIDATION_FAILED")
                }
            assertThat(model.calls).isEmpty()
            assertThat(taskRows(dayAgent)).isEqualTo(beforeGlobal)
            InfoDeskFixtures.resetSwitches(killSwitches, agents)

            val beforeAgent = taskRows(dayAgent)
            InfoDeskFixtures.engageAgent(killSwitches, dayAgent)
            assertThatThrownBy { desk.reply(user, "안녕하세요") }
                .isInstanceOfSatisfying(ProblemException::class.java) {
                    assertThat(it.status).isEqualTo(409)
                    assertThat(it.code).isEqualTo("AI_TASK_NOT_PERMITTED")
                }
            assertThat(model.calls).isEmpty()
            assertThat(taskRows(dayAgent)).isEqualTo(beforeAgent)
            InfoDeskFixtures.resetSwitches(killSwitches, agents)

            val beforeExpired = taskRows(dayAgent)
            clock.now = kst("12:00", "2028-02-01")
            assertThatThrownBy { desk.reply(user, "안녕하세요") }
                .isInstanceOfSatisfying(ProblemException::class.java) {
                    assertThat(it.status).isEqualTo(409)
                    assertThat(it.code).isEqualTo("AI_TASK_NOT_PERMITTED")
                }
            assertThat(model.calls).isEmpty()
            assertThat(taskRows(dayAgent)).isEqualTo(beforeExpired)
        }

        @Test
        fun `stopping or expiring during inference suppresses answered, held and failed replies`() {
            val cases =
                listOf<Pair<() -> Unit, InferenceResult>>(
                    { InfoDeskFixtures.engageGlobal(killSwitches) } to
                        InferenceResult.Completed(UUID.randomUUID(), "Mock inference completed.", JsonNodeFactory.instance.objectNode()),
                    { InfoDeskFixtures.engageAgent(killSwitches, dayAgent) } to
                        InferenceResult.Completed(UUID.randomUUID(), "그건 나중에 알려 줄게.", JsonNodeFactory.instance.objectNode()),
                    { InfoDeskFixtures.engageGlobal(killSwitches) } to
                        InferenceResult.Failed(503, "UPSTREAM_UNAVAILABLE"),
                    { InfoDeskFixtures.engageAgent(killSwitches, dayAgent) } to
                        InferenceResult.InProgress,
                    { InfoDeskFixtures.engageGlobal(killSwitches) } to
                        InferenceResult.Unconfirmed(504),
                    { clock.now = kst("12:00", "2028-02-01") } to
                        InferenceResult.Completed(UUID.randomUUID(), "Mock inference completed.", JsonNodeFactory.instance.objectNode()),
                )
            cases.forEach { (stopDuringInference, outcome) ->
                clock.now = kst("12:00")
                model.reset()
                InfoDeskFixtures.resetSwitches(killSwitches, agents)
                model.respond = {
                    stopDuringInference()
                    outcome
                }
                assertThatThrownBy { desk.reply(user, "안녕하세요") }
                    .isInstanceOfSatisfying(ProblemException::class.java) {
                        assertThat(it.status).isEqualTo(409)
                        assertThat(it.code).isEqualTo("AI_TASK_NOT_PERMITTED")
                    }
                assertThat(model.calls).hasSize(1)
            }
        }

        private fun texts(node: tools.jackson.databind.JsonNode) = (0 until node.size()).map { node[it].asString() }

        private fun rows(user: UUID): Int =
            db
                .sql("SELECT count(*) FROM ai_info_desk_handoff_memo WHERE user_id = :user")
                .param("user", user)
                .query(Int::class.java)
                .single()

        private fun taskRows(agent: UUID): Int =
            db
                .sql("SELECT count(*) FROM ai_task WHERE agent_id = :agent")
                .param("agent", agent)
                .query(Int::class.java)
                .single()

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                AgentTestProperties.register(registry)
                registry.add("ai.agent.info-desk.handoff-memo.enabled") { true }
                registry.add("ai.agent.info-desk.handoff-memo.purge-delay-ms") { 3_600_000 }
                registry.add("ai.agent.info-desk.personas-path") { InfoDeskFixtures.personaFile }
                registry.add("ai.agent.info-desk.keepers.DAY_KEEPER.agent-id") { dayAgent.toString() }
                registry.add("ai.agent.info-desk.keepers.DAY_KEEPER.persona-key") { "fake-day" }
                registry.add("ai.agent.info-desk.keepers.NIGHT_KEEPER.agent-id") { nightAgent.toString() }
                registry.add("ai.agent.info-desk.keepers.NIGHT_KEEPER.persona-key") { "fake-night" }
            }
        }
    }
