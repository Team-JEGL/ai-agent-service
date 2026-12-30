package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.InfoDeskFixtures.kst
import com.github.teamjegl.ai.agent.infodesk.HandoffItem
import com.github.teamjegl.ai.agent.infodesk.HandoffItemType
import com.github.teamjegl.ai.agent.infodesk.HandoffMemoService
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
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.ObjectMapper
import java.time.LocalTime
import java.time.ZoneId

/** The shipped configuration: handoff memo off (Q-14 undecided), no keepers or personas injected. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AgentTestBeans::class, InfoDeskTestBeans::class)
class InfoDeskDefaultsTest
    @Autowired
    constructor(
        private val properties: AgentProperties,
        private val memos: HandoffMemoService,
        private val desk: InfoDeskReplyService,
        private val killSwitches: KillSwitchService,
        private val agents: AgentStore,
        private val clock: TestClock,
        private val db: JdbcClient,
        mapper: ObjectMapper,
        @LocalServerPort port: Int,
    ) {
        private val ids = UuidV7Generator()
        private val http = InfoDeskHttp(port, mapper)

        @Test
        fun `application yml binds the KST clock and keeps the handoff memo off`() {
            val desk = properties.infoDesk
            assertThat(desk.zone).isEqualTo(ZoneId.of("Asia/Seoul"))
            assertThat(desk.phaseStarts)
                .containsEntry(VillagePhase.DAWN, LocalTime.of(6, 0))
                .containsEntry(VillagePhase.DAY, LocalTime.of(7, 0))
                .containsEntry(VillagePhase.DUSK, LocalTime.of(18, 0))
                .containsEntry(VillagePhase.NIGHT, LocalTime.of(19, 0))
            assertThat(desk.phaseKeepers[VillagePhase.DUSK]).isEqualTo(KeeperRole.DAY_KEEPER)
            assertThat(desk.keepers).isEmpty()
            assertThat(desk.modelId).isEqualTo("mock:fixture-v1")
            assertThat(desk.handoffMemo.enabled).isFalse()
        }

        @Test
        fun `while off nothing is stored or delivered, but reading and deleting still work`() {
            val user = ids.next()
            val reader = TestIssuer.user(user, "ai.info-desk:read", "ai-agent-service")
            val writer = TestIssuer.user(user, "ai.info-desk.handoff:write", "ai-agent-service")
            clock.now = kst("12:00")

            val view = http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-consent", reader))
            assertThat(view["featureEnabled"].asBoolean()).isFalse()
            assertThat(view["consented"].asBoolean()).isFalse()
            http.assertProblem(
                http.send("PUT", "/api/v1/ai/info-desk/handoff-consent", writer, """{"itemTypes":["PREFERRED_NAME"]}"""),
                409,
                "AI_HANDOFF_MEMO_DISABLED",
            )
            assertThatThrownBy { memos.handOver(user, ids.next(), listOf(HandoffItem(HandoffItemType.PREFERRED_NAME, "가짜"))) }
                .isInstanceOfSatisfying(ProblemException::class.java) { assertThat(it.code).isEqualTo("AI_HANDOFF_MEMO_DISABLED") }
            assertThat(memos.deliver(user, ids.next(), kst("12:00"))).isEmpty()
            assertThat(http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-memos", reader))["items"].isEmpty).isTrue()
            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-memos", writer).statusCode()).isEqualTo(204)
            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-consent", writer).statusCode()).isEqualTo(204)
            val stored = db.sql("SELECT count(*) FROM ai_info_desk_handoff_consent WHERE user_id = :u").param("u", user)
            assertThat(stored.query(Int::class.java).single()).isZero()
        }

        @Test
        fun `while off, data left from before can still be read and deleted but is never delivered`() {
            val user = ids.next()
            val reader = TestIssuer.user(user, "ai.info-desk:read", "ai-agent-service")
            val writer = TestIssuer.user(user, "ai.info-desk.handoff:write", "ai-agent-service")
            clock.now = kst("12:00")
            // Rows stored while the feature was on.
            db
                .sql(
                    """
                    INSERT INTO ai_info_desk_handoff_consent (user_id, item_types, consented_at, updated_at)
                    VALUES (:user, ARRAY['PREFERRED_NAME', 'OPEN_REQUEST'], :at, :at)
                    """.trimIndent(),
                ).param("user", user)
                .param("at", java.sql.Timestamp.from(kst("11:00")))
                .update()
            listOf("PREFERRED_NAME" to "테스트 손님", "OPEN_REQUEST" to "가짜 요청").forEach { (type, content) ->
                db
                    .sql(
                        """
                        INSERT INTO ai_info_desk_handoff_memo (id, user_id, item_type, content, from_role, from_agent_id,
                            to_role, created_at, expires_at)
                        VALUES (:id, :user, :type, :content, 'DAY_KEEPER', :agent, 'NIGHT_KEEPER', :created, :expires)
                        """.trimIndent(),
                    ).param("id", ids.next())
                    .param("user", user)
                    .param("type", type)
                    .param("content", content)
                    .param("agent", ids.next())
                    .param("created", java.sql.Timestamp.from(kst("11:00")))
                    .param("expires", java.sql.Timestamp.from(kst("07:00", "2026-12-25")))
                    .update()
            }

            val consent = http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-consent", reader))
            assertThat(consent["featureEnabled"].asBoolean()).isFalse()
            assertThat(consent["consented"].asBoolean()).isTrue()
            val listed = http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-memos", reader))["items"]
            assertThat((0 until listed.size()).map { listed[it]["itemType"].asString() })
                .containsExactlyInAnyOrder("PREFERRED_NAME", "OPEN_REQUEST")
            assertThat(memos.memosOf(user)).hasSize(2)
            // Nothing reaches a keeper while off, at any time of the shift.
            listOf(kst("12:00"), kst("20:00"), kst("06:30", "2026-12-25")).forEach { at ->
                assertThat(memos.deliver(user, ids.next(), at)).isEmpty()
            }

            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-memos", writer).statusCode()).isEqualTo(204)
            assertThat(count("ai_info_desk_handoff_memo", user)).isZero()
            assertThat(http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-memos", reader))["items"].isEmpty).isTrue()
            assertThat(count("ai_info_desk_handoff_consent", user)).isEqualTo(1)
            assertThat(http.send("DELETE", "/api/v1/ai/info-desk/handoff-consent", writer).statusCode()).isEqualTo(204)
            assertThat(count("ai_info_desk_handoff_consent", user)).isZero()
            assertThat(http.json(http.send("GET", "/api/v1/ai/info-desk/handoff-consent", reader))["consented"].asBoolean()).isFalse()
        }

        private fun count(
            table: String,
            user: java.util.UUID,
        ): Int =
            db
                .sql("SELECT count(*) FROM $table WHERE user_id = :u")
                .param("u", user)
                .query(Int::class.java)
                .single()

        @Test
        fun `without injected keepers the desk is unstaffed and the shift has no keeper user`() {
            clock.now = kst("20:00")
            val reader = TestIssuer.user(ids.next(), "ai.info-desk:read", "ai-agent-service")
            val shift = http.json(http.send("GET", "/api/v1/ai/info-desk/shift", reader))
            assertThat(shift["keeperRole"].asString()).isEqualTo("NIGHT_KEEPER")
            assertThat(shift["keeperUserId"].isNull).isTrue()
            assertThatThrownBy { desk.reply(ids.next(), "안녕하세요") }
                .isInstanceOfSatisfying(ProblemException::class.java) {
                    assertThat(it.status).isEqualTo(503)
                    assertThat(it.code).isEqualTo("AI_INFO_DESK_UNSTAFFED")
                }
            try {
                InfoDeskFixtures.engageGlobal(killSwitches)
                assertThatThrownBy { desk.reply(ids.next(), "안녕하세요") }
                    .isInstanceOfSatisfying(ProblemException::class.java) {
                        assertThat(it.status).isEqualTo(503)
                        assertThat(it.code).isEqualTo("AI_INFO_DESK_UNSTAFFED")
                    }
            } finally {
                InfoDeskFixtures.resetSwitches(killSwitches, agents)
            }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = AgentTestProperties.register(registry)
        }
    }
