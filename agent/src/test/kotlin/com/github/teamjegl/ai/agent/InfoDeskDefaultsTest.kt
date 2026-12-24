package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.InfoDeskFixtures.kst
import com.github.teamjegl.ai.agent.infodesk.HandoffItem
import com.github.teamjegl.ai.agent.infodesk.HandoffItemType
import com.github.teamjegl.ai.agent.infodesk.HandoffMemoService
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReplyService
import com.github.teamjegl.ai.agent.infodesk.KeeperRole
import com.github.teamjegl.ai.agent.infodesk.VillagePhase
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
        fun `without injected keepers the desk is unstaffed and the shift has no keeper user`() {
            clock.now = kst("20:00")
            val reader = TestIssuer.user(ids.next(), "ai.info-desk:read", "ai-agent-service")
            val shift = http.json(http.send("GET", "/api/v1/ai/info-desk/shift", reader))
            assertThat(shift["keeperRole"].asString()).isEqualTo("NIGHT_KEEPER")
            assertThat(shift["keeperUserId"].isNull).isTrue()
            assertThatThrownBy { desk.reply(ids.next(), "안녕하세요") }
                .isInstanceOfSatisfying(ProblemException::class.java) { assertThat(it.code).isEqualTo("AI_INFO_DESK_UNSTAFFED") }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = AgentTestProperties.register(registry)
        }
    }
