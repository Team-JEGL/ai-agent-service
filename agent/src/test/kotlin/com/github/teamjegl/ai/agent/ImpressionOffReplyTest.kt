package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.InfoDeskFixtures.dayAgent
import com.github.teamjegl.ai.agent.InfoDeskFixtures.kst
import com.github.teamjegl.ai.agent.impression.ImpressionService
import com.github.teamjegl.ai.agent.impression.ImpressionSignal
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReply
import com.github.teamjegl.ai.agent.infodesk.InfoDeskReplyService
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.Connection
import javax.sql.DataSource

/** Counts the connections the calling thread takes, so background jobs do not disturb the count. */
class CountingDataSource(
    target: DataSource,
) : DelegatingDataSource(target) {
    private val taken = ThreadLocal.withInitial { 0 }

    override fun getConnection(): Connection {
        taken.set(taken.get() + 1)
        return super.getConnection()
    }

    fun takenBy(action: () -> Unit): Int {
        val before = taken.get()
        action()
        return taken.get() - before
    }
}

/** Imported by a test class to wrap its data source. */
class CountingDataSourcePostProcessor : BeanPostProcessor {
    override fun postProcessAfterInitialization(
        bean: Any,
        beanName: String,
    ): Any = if (bean is DataSource) CountingDataSource(bean) else bean
}

/** The info desk staffed with fake keepers while AI impressions are off, as shipped. */
@SpringBootTest
@Import(AgentTestBeans::class, InfoDeskTestBeans::class, CountingDataSourcePostProcessor::class)
class ImpressionOffReplyTest
    @Autowired
    constructor(
        private val impressions: ImpressionService,
        private val desk: InfoDeskReplyService,
        private val model: RecordingModel,
        private val clock: TestClock,
        private val db: JdbcClient,
        private val connections: DataSource,
    ) {
        private val user = UuidV7Generator().next()

        @Test
        fun `counting a signal and reading the tone take no database connection`() {
            val counter = connections as CountingDataSource
            assertThat(counter.takenBy { impressions.consentedAt(user) }).describedAs("the counter works").isEqualTo(1)
            assertThat(counter.takenBy { impressions.record(user, dayAgent, ImpressionSignal.TALKED) }).isZero()
            assertThat(counter.takenBy { impressions.toneStage(user, dayAgent) }).isZero()
            assertThat(counter.takenBy { impressions.reflectFinishedDays() }).isZero()
        }

        @Test
        fun `a reply ignores impressions left from before and leaves them as they were`() {
            InfoDeskFixtures.ensureKeepers()
            clock.now = kst("12:00")
            desk.reply(user, "안녕하세요")
            val plain = model.calls.last().systemInstruction
            listOf(
                "INSERT INTO ai_impression_consent VALUES (:user, now())",
                "INSERT INTO ai_impression VALUES (:user, '$dayAgent', 7, now())",
                "INSERT INTO ai_impression_signal VALUES (:user, '$dayAgent', '2026-12-24', 'TALKED', 1)",
            ).forEach { db.sql(it).param("user", user).update() }

            assertThat(desk.reply(user, "안녕하세요")).isInstanceOf(InfoDeskReply.Answered::class.java)
            assertThat(model.calls.last().systemInstruction).isEqualTo(plain)
            assertThat(number("SELECT sum(occurrences) FROM ai_impression_signal WHERE user_id = :user")).isEqualTo(1)
            assertThat(number("SELECT sum(score) FROM ai_impression WHERE user_id = :user")).isEqualTo(7)
        }

        private fun number(sql: String): Int =
            db
                .sql(sql)
                .param("user", user)
                .query(Int::class.java)
                .single()

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                AgentTestProperties.register(registry)
                InfoDeskFixtures.registerKeepers(registry)
            }
        }
    }
