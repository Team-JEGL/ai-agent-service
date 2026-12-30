package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.InfoDeskFixtures.dayAgent
import com.github.teamjegl.ai.agent.InfoDeskFixtures.kst
import com.github.teamjegl.ai.agent.InfoDeskFixtures.nightAgent
import com.github.teamjegl.ai.agent.gateway.InferenceResult
import com.github.teamjegl.ai.agent.impression.ImpressionService
import com.github.teamjegl.ai.agent.impression.ImpressionSignal
import com.github.teamjegl.ai.agent.impression.ImpressionStage
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReply
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReplyService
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
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.nio.file.Files
import java.util.UUID

/** AI impressions switched on (as they would be once Q-14 is decided), fake keepers only. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AgentTestBeans::class, InfoDeskTestBeans::class)
class ImpressionApiTest
    @Autowired
    constructor(
        private val impressions: ImpressionService,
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
        private val reader = TestIssuer.user(user, "ai.impression:read", "ai-agent-service")
        private val writer = TestIssuer.user(user, "ai.impression:write", "ai-agent-service")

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
        fun `routes need a user token with the right scope`() {
            http.assertProblem(http.send("GET", LIST, null), 401, "AUTH_UNAUTHENTICATED")
            http.assertProblem(http.send("GET", LIST, writer), 403, "AUTH_INSUFFICIENT_SCOPE")
            http.assertProblem(http.send("PUT", CONSENT, reader), 403, "AUTH_INSUFFICIENT_SCOPE")
            http.assertProblem(http.send("DELETE", CONSENT, reader), 403, "AUTH_INSUFFICIENT_SCOPE")
            val desk = TestIssuer.user(user, "ai.info-desk:read", "ai-agent-service")
            http.assertProblem(http.send("GET", LIST, desk), 403, "AUTH_INSUFFICIENT_SCOPE")
            val service = TestIssuer.service("web-bff", "ai.impression:read", "ai-agent-service")
            http.assertProblem(http.send("GET", LIST, service), 403, "AUTH_FORBIDDEN")
        }

        @Test
        fun `nothing is counted before the user opts in`() {
            desk.reply(user, "안녕하세요")
            impressions.record(user, dayAgent, ImpressionSignal.UNFRIENDLY)
            assertThat(rows("ai_impression_signal", user)).isZero()
            // The database refuses it as well.
            assertThatThrownBy { score(user, dayAgent, 1) }.isInstanceOf(DataIntegrityViolationException::class.java)

            val before = http.send("GET", CONSENT, reader)
            assertThat(ApiContract.errors("AiImpressionConsent", before.body())).isEmpty()
            assertThat(http.json(before)["consented"].asBoolean()).isFalse()
            val agreed = http.send("PUT", CONSENT, writer)
            assertThat(agreed.statusCode()).isEqualTo(200)
            assertThat(ApiContract.errors("AiImpressionConsent", agreed.body())).isEmpty()
            assertThat(http.json(agreed)["consentedAt"].asString()).isEqualTo(kst("12:00").toString())
            // Agreeing again keeps the first consent time.
            clock.now = kst("13:00")
            assertThat(http.json(http.send("PUT", CONSENT, writer))["consentedAt"].asString()).isEqualTo(kst("12:00").toString())

            desk.reply(user, "안녕하세요")
            assertThat(rows("ai_impression_signal", user)).isEqualTo(1)
        }

        @Test
        fun `the batch applies finished village days once and at most one point a day`() {
            impressions.agree(user)
            repeat(5) { desk.reply(user, "안녕하세요") }
            impressions.reflectFinishedDays()
            assertThat(scoreOf(user, dayAgent)).describedAs("today is not finished").isNull()

            clock.now = kst("00:10", "2026-12-25")
            impressions.reflectFinishedDays()
            assertThat(scoreOf(user, dayAgent)).isEqualTo(1)
            assertThat(rows("ai_impression_signal", user)).isZero()
            impressions.reflectFinishedDays()
            assertThat(scoreOf(user, dayAgent)).describedAs("run again").isEqualTo(1)

            // A late batch applies each missed day on its own: two talked days, then a hostile one.
            listOf("2026-12-25", "2026-12-26").forEach {
                clock.now = kst("12:00", it)
                impressions.record(user, dayAgent, ImpressionSignal.TALKED)
            }
            clock.now = kst("12:00", "2026-12-27")
            impressions.record(user, dayAgent, ImpressionSignal.TALKED)
            impressions.record(user, dayAgent, ImpressionSignal.UNFRIENDLY)
            clock.now = kst("00:10", "2026-12-30")
            impressions.reflectFinishedDays()
            assertThat(scoreOf(user, dayAgent)).isEqualTo(2)
            assertThat(scoreOf(user, nightAgent)).isNull()
        }

        @Test
        fun `scores stay within the range and the batch pages through all users`() {
            val users = List(5) { ids.next() }
            users.forEachIndexed { index, id ->
                impressions.agree(id)
                score(id, dayAgent, if (index % 2 == 0) 10 else -10)
                impressions.record(id, dayAgent, if (index % 2 == 0) ImpressionSignal.TALKED else ImpressionSignal.UNFRIENDLY)
            }
            clock.now = kst("00:10", "2026-12-25")
            impressions.reflectFinishedDays()
            assertThat(users.map { scoreOf(it, dayAgent) }).containsExactly(10, -10, 10, -10, 10)
            assertThat(users.sumOf { rows("ai_impression_signal", it) }).isZero()
        }

        @Test
        fun `users see only their own stage word, by each AI's own thresholds and without the number`() {
            impressions.agree(user)
            score(user, dayAgent, 3)
            score(user, nightAgent, 3)
            val response = http.send("GET", LIST, reader)
            assertThat(ApiContract.errors("AiImpressionList", response.body())).isEmpty()
            assertThat(response.body()).doesNotContain("score").doesNotContain(dayAgent.toString())
            val items = http.json(response)["items"]
            val labels = (0 until items.size()).associate { items[it]["aiUserId"].asString() to items[it]["stageLabel"].asString() }
            assertThat(labels).isEqualTo(
                mapOf(InfoDeskFixtures.dayUser.toString() to "아는 사이", InfoDeskFixtures.nightUser.toString() to "친한 사이"),
            )
            score(user, dayAgent, -4)
            assertThat(http.send("GET", LIST, reader).body()).contains("거리 둠")

            val other = ids.next()
            val otherReader = TestIssuer.user(other, "ai.impression:read", "ai-agent-service")
            assertThat(http.json(http.send("GET", LIST, otherReader))["items"].isEmpty).isTrue()
            val otherWriter = TestIssuer.user(other, "ai.impression:write", "ai-agent-service")
            assertThat(http.send("DELETE", CONSENT, otherWriter).statusCode()).isEqualTo(204)
            assertThat(rows("ai_impression", user)).isEqualTo(2)
        }

        @Test
        fun `an impression colours small talk but never an answer about server facts`() {
            impressions.agree(user)
            score(user, dayAgent, 7)
            desk.reply(user, "안녕하세요")
            assertThat(model.calls.last().systemInstruction).contains("친한 사이처럼")
            desk.reply(user, "참가비 알려줘", GuardCases.facts)
            assertThat(model.calls.last().systemInstruction).doesNotContain("친한 사이처럼")
            desk.reply(ids.next(), "안녕하세요")
            assertThat(model.calls.last().systemInstruction).doesNotContain("친한 사이처럼")
        }

        @Test
        fun `a held answer is not counted`() {
            impressions.agree(user)
            model.output = "그건 나중에 알려 줄게."
            assertThat(desk.reply(user, "질문")).isInstanceOf(InfoDeskReply.Held::class.java)
            assertThat(rows("ai_impression_signal", user)).isZero()
        }

        @Test
        fun `stopping or expiring during inference does not record an impression signal`() {
            impressions.agree(user)
            val stopActions =
                listOf<() -> Unit>(
                    { InfoDeskFixtures.engageAgent(killSwitches, dayAgent) },
                    { InfoDeskFixtures.engageGlobal(killSwitches) },
                    { clock.now = kst("12:00", "2028-02-01") },
                )
            stopActions.forEach { stopDuringInference ->
                clock.now = kst("12:00")
                model.reset()
                InfoDeskFixtures.resetSwitches(killSwitches, agents)
                model.respond = {
                    stopDuringInference()
                    InferenceResult.Completed(UUID.randomUUID(), "Mock inference completed.", JsonNodeFactory.instance.objectNode())
                }
                assertThatThrownBy { desk.reply(user, "안녕하세요") }
                    .isInstanceOfSatisfying(ProblemException::class.java) {
                        assertThat(it.status).isEqualTo(409)
                        assertThat(it.code).isEqualTo("AI_TASK_NOT_PERMITTED")
                    }
                assertThat(model.calls).hasSize(1)
                assertThat(rows("ai_impression_signal", user)).isZero()
            }

            // Control: once running normally again, the impression feature really counts the answer.
            clock.now = kst("12:00")
            model.reset()
            InfoDeskFixtures.resetSwitches(killSwitches, agents)
            assertThat(desk.reply(user, "안녕하세요")).isInstanceOf(InfoDeskReply.Answered::class.java)
            assertThat(rows("ai_impression_signal", user)).isEqualTo(1)
        }

        @Test
        fun `withdrawing deletes the consent, impressions and pending signals at once`() {
            impressions.agree(user)
            score(user, dayAgent, 5)
            impressions.record(user, dayAgent, ImpressionSignal.TALKED)
            assertThat(impressions.toneStage(user, dayAgent)).isEqualTo(ImpressionStage.FAMILIAR)

            assertThat(http.send("DELETE", CONSENT, writer).statusCode()).isEqualTo(204)
            TABLES.forEach { assertThat(rows(it, user)).describedAs(it).isZero() }
            assertThat(impressions.toneStage(user, dayAgent)).isNull()
            assertThat(http.send("DELETE", CONSENT, writer).statusCode()).isEqualTo(204)

            clock.now = kst("00:10", "2026-12-25")
            impressions.reflectFinishedDays()
            assertThat(rows("ai_impression", user)).isZero()
        }

        private fun score(
            user: UUID,
            agent: UUID,
            score: Int,
        ) {
            db
                .sql(
                    """
                    INSERT INTO ai_impression (user_id, agent_id, score, updated_at) VALUES (:user, :agent, :score, now())
                    ON CONFLICT (user_id, agent_id) DO UPDATE SET score = EXCLUDED.score
                    """.trimIndent(),
                ).param("user", user)
                .param("agent", agent)
                .param("score", score)
                .update()
        }

        private fun scoreOf(
            user: UUID,
            agent: UUID,
        ): Int? =
            db
                .sql("SELECT score FROM ai_impression WHERE user_id = :user AND agent_id = :agent")
                .param("user", user)
                .param("agent", agent)
                .query { row, _ -> row.getInt("score") }
                .optional()
                .orElse(null)

        private fun rows(
            table: String,
            user: UUID,
        ): Int =
            db
                .sql("SELECT count(*) FROM $table WHERE user_id = :user")
                .param("user", user)
                .query(Int::class.java)
                .single()

        companion object {
            private const val LIST = "/api/v1/ai/impressions"
            private const val CONSENT = "/api/v1/ai/impressions/consent"
            private val TABLES = listOf("ai_impression_consent", "ai_impression_signal", "ai_impression")

            /** The fake night keeper warms up faster than the default thresholds. */
            private val personaFile: String by lazy {
                val file = Files.createTempFile("fake-impression-personas", ".json")
                file.toFile().deleteOnExit()
                Files.writeString(
                    file,
                    """
                    {"personas":[
                      {"key":"fake-day","displayName":"테스트 낮지기"},
                      {"key":"fake-night","displayName":"테스트 밤지기",
                       "impressionThresholds":{"distantAt":-2,"familiarAt":1,"closeAt":3}}
                    ]}
                    """.trimIndent(),
                )
                file.toString()
            }

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                AgentTestProperties.register(registry)
                registry.add("ai.agent.impression.enabled") { true }
                registry.add("ai.agent.impression.batch-cron") { "-" }
                registry.add("ai.agent.impression.batch-size") { 2 }
                registry.add("ai.agent.info-desk.personas-path") { personaFile }
                registry.add("ai.agent.info-desk.keepers.DAY_KEEPER.agent-id") { dayAgent.toString() }
                registry.add("ai.agent.info-desk.keepers.DAY_KEEPER.persona-key") { "fake-day" }
                registry.add("ai.agent.info-desk.keepers.NIGHT_KEEPER.agent-id") { nightAgent.toString() }
                registry.add("ai.agent.info-desk.keepers.NIGHT_KEEPER.persona-key") { "fake-night" }
            }
        }
    }
