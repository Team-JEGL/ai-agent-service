package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.InfoDeskFixtures.dayAgent
import com.github.teamjegl.ai.agent.InfoDeskFixtures.kst
import com.github.teamjegl.ai.agent.impression.ImpressionService
import com.github.teamjegl.ai.agent.impression.ImpressionSignal
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Consent, withdrawal, counting and the batch meeting on one user. Each test runs one side in an open transaction,
 * waits until the database reports the other side as blocked by it, and only then commits, so the order is fixed.
 */
@SpringBootTest
@Import(AgentTestBeans::class, InfoDeskTestBeans::class)
class ImpressionConcurrencyTest
    @Autowired
    constructor(
        private val impressions: ImpressionService,
        private val transactions: TransactionTemplate,
        private val clock: TestClock,
        private val db: JdbcClient,
        private val scheduled: ScheduledTaskHolder,
    ) {
        private val user = UuidV7Generator().next()
        private val observer = AgentTestProperties.migratorJdbc()

        @BeforeEach
        fun setUp() {
            InfoDeskFixtures.ensureKeepers()
            clock.now = kst("12:00")
        }

        @Test
        fun `batches running at the same time apply a day once`() {
            talkedYesterday()
            whileOpen({ lockConsent() }, List(2) { { impressions.reflectFinishedDays() } })
            assertThat(number("SELECT sum(score) FROM ai_impression WHERE user_id = :user")).isEqualTo(1)
            assertThat(rows("ai_impression_signal")).isZero()
        }

        @Test
        fun `counting and the batch leave nothing behind when a withdrawal gets there first`() {
            talkedYesterday()
            whileOpen({ impressions.withdraw(user) }, listOf({ talk() }, { impressions.reflectFinishedDays() }))
            assertNothingLeft()
        }

        @Test
        fun `a withdrawal waits for a running count and deletes it`() {
            impressions.agree(user)
            whileOpen({ talk() }, listOf { impressions.withdraw(user) })
            assertNothingLeft()
        }

        @Test
        fun `a withdrawal waits for a running batch and deletes its result`() {
            talkedYesterday()
            whileOpen({
                impressions.reflectFinishedDays()
                assertThat(rows("ai_impression")).isEqualTo(1)
            }, listOf { impressions.withdraw(user) })
            assertNothingLeft()
        }

        @Test
        fun `agreeing again holds the consent it reports until it commits`() {
            val first = impressions.agree(user)
            clock.now = kst("13:00")
            whileOpen({
                assertThat(impressions.agree(user)).isEqualTo(first)
                assertThat(rows("ai_impression_consent")).isEqualTo(1)
            }, listOf { impressions.withdraw(user) })
            assertNothingLeft()
        }

        @Test
        fun `agreeing during a withdrawal stores a new consent`() {
            impressions.agree(user)
            clock.now = kst("13:00")
            val agreed = whileOpen({ impressions.withdraw(user) }, listOf { impressions.agree(user) }).single()
            assertThat(agreed).isEqualTo(kst("13:00"))
            assertThat(impressions.consentedAt(user)).isEqualTo(agreed)
        }

        @Test
        fun `batch-cron also switches the schedule off`() {
            assertThat(scheduled.scheduledTasks.filter { "reflectFinishedDays" in it.task.toString() }).isEmpty()
        }

        private fun talk() = impressions.record(user, dayAgent, ImpressionSignal.TALKED)

        private fun talkedYesterday() {
            impressions.agree(user)
            talk()
            clock.now = kst("00:10", "2026-12-25")
        }

        private fun lockConsent() {
            db
                .sql("SELECT consented_at FROM ai_impression_consent WHERE user_id = :user FOR UPDATE")
                .param("user", user)
                .query { row, _ -> row.getTimestamp(1) }
                .single()
        }

        /** Runs [first] in a transaction that commits only once all of [others], started after it, wait for it. */
        private fun <T> whileOpen(
            first: () -> Unit,
            others: List<() -> T>,
        ): List<T> =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val running = mutableListOf<Future<T>>()
                transactions.executeWithoutResult {
                    first()
                    val pid = db.sql("SELECT pg_backend_pid()").query(Int::class.java).single()
                    others.forEach { running += executor.submit(Callable { it() }) }
                    awaitBlockedBy(pid, others.size)
                }
                running.map { it.get(WAIT.toSeconds(), TimeUnit.SECONDS) }
            }

        /** Waiting for the same row queues up, so whoever waits for a waiter counts too. */
        private fun awaitBlockedBy(
            pid: Int,
            expected: Int,
        ) {
            val deadline = Instant.now() + WAIT
            var blocked = 0
            while (blocked < expected && Instant.now() < deadline) {
                blocked =
                    observer
                        .sql(
                            """
                            WITH RECURSIVE waiting AS (
                                SELECT pid, pg_blocking_pids(pid) AS blockers FROM pg_stat_activity
                                WHERE datname = current_database()
                            ), blocked (pid) AS (
                                SELECT CAST(:pid AS INTEGER)
                                UNION
                                SELECT w.pid FROM waiting w JOIN blocked b ON b.pid = ANY (w.blockers)
                            )
                            SELECT count(*) - 1 FROM blocked
                            """.trimIndent(),
                        ).param("pid", pid)
                        .query(Int::class.java)
                        .single()
            }
            assertThat(blocked).describedAs("calls waiting for the open transaction").isEqualTo(expected)
        }

        private fun assertNothingLeft() {
            listOf("ai_impression_consent", "ai_impression_signal", "ai_impression").forEach {
                assertThat(rows(it)).describedAs(it).isZero()
            }
        }

        private fun rows(table: String): Int = number("SELECT count(*) FROM $table WHERE user_id = :user")

        private fun number(sql: String): Int =
            db
                .sql(sql)
                .param("user", user)
                .query(Int::class.java)
                .single()

        companion object {
            private val WAIT = Duration.ofSeconds(20)

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                AgentTestProperties.register(registry)
                InfoDeskFixtures.registerKeepers(registry)
                registry.add("ai.agent.impression.enabled") { true }
                registry.add("ai.agent.impression.batch-cron") { "-" }
            }
        }
    }
