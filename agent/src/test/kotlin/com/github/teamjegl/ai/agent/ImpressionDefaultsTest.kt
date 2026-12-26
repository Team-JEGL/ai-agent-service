package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.InfoDeskFixtures.dayAgent
import com.github.teamjegl.ai.agent.InfoDeskFixtures.kst
import com.github.teamjegl.ai.agent.impression.ImpressionProperties
import com.github.teamjegl.ai.agent.impression.ImpressionService
import com.github.teamjegl.ai.agent.impression.ImpressionSignal
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestIssuer
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.config.CronTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.scheduling.support.SimpleTriggerContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.ZoneOffset

/** The shipped configuration: AI impressions off (Q-14 undecided). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AgentTestBeans::class, InfoDeskTestBeans::class)
class ImpressionDefaultsTest
    @Autowired
    constructor(
        private val properties: AgentProperties,
        private val impressions: ImpressionService,
        private val clock: TestClock,
        private val db: JdbcClient,
        private val environment: Environment,
        private val scheduled: ScheduledTaskHolder,
        mapper: ObjectMapper,
        @LocalServerPort port: Int,
    ) {
        private val http = InfoDeskHttp(port, mapper)
        private val user = UuidV7Generator().next()
        private val reader = TestIssuer.user(user, "ai.impression:read", "ai-agent-service")
        private val writer = TestIssuer.user(user, "ai.impression:write", "ai-agent-service")

        @Test
        fun `application yml keeps the feature off and matches the code defaults`() {
            assertThat(properties.impression.enabled).isFalse()
            assertThat(properties.impression).isEqualTo(ImpressionProperties())
        }

        @Test
        fun `the batch is scheduled from batch-cron at ten past midnight on the village clock`() {
            assertThat(environment.getProperty("ai.agent.impression.batch-cron")).isEqualTo("0 10 0 * * *")
            val batch = scheduled.scheduledTasks.map { it.task }.single { "reflectFinishedDays" in it.toString() } as CronTask
            assertThat(batch.expression).isEqualTo("0 10 0 * * *")
            val noon = SimpleTriggerContext(Clock.fixed(kst("12:00"), ZoneOffset.UTC))
            assertThat(batch.trigger.nextExecution(noon)).isEqualTo(kst("00:10", "2026-12-25"))
        }

        @Test
        fun `while off nobody can opt in`() {
            http.assertProblem(http.send("PUT", CONSENT, writer), 409, "AI_IMPRESSION_DISABLED")
            val consent = http.json(http.send("GET", CONSENT, reader))
            assertThat(consent["featureEnabled"].asBoolean()).isFalse()
            assertThat(consent["consented"].asBoolean()).isFalse()
        }

        @Test
        fun `while off, data left from before is not used or changed but can be seen and deleted`() {
            InfoDeskFixtures.ensureKeepers()
            listOf(
                "INSERT INTO ai_impression_consent VALUES (:user, now())",
                "INSERT INTO ai_impression VALUES (:user, '$dayAgent', 7, now())",
                "INSERT INTO ai_impression_signal VALUES (:user, '$dayAgent', '2026-12-23', 'UNFRIENDLY', 1)",
            ).forEach { db.sql(it).param("user", user).update() }
            clock.now = kst("12:00")

            impressions.record(user, dayAgent, ImpressionSignal.TALKED)
            impressions.reflectFinishedDays()
            assertThat(impressions.toneStage(user, dayAgent)).isNull()
            assertThat(count("ai_impression_signal")).isEqualTo(1)
            assertThat(http.json(http.send("GET", "/api/v1/ai/impressions", reader))["items"][0]["stage"].asString()).isEqualTo("CLOSE")

            assertThat(http.send("DELETE", CONSENT, writer).statusCode()).isEqualTo(204)
            listOf("ai_impression_consent", "ai_impression", "ai_impression_signal").forEach { assertThat(count(it)).isZero() }
        }

        private fun count(table: String): Int =
            db
                .sql("SELECT count(*) FROM $table WHERE user_id = :user")
                .param("user", user)
                .query(Int::class.java)
                .single()

        companion object {
            private const val CONSENT = "/api/v1/ai/impressions/consent"

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = AgentTestProperties.register(registry)
        }
    }
