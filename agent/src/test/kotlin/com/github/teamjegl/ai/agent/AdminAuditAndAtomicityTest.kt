package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.audit.AdminAudit
import com.github.teamjegl.ai.agent.audit.AuditContext
import com.github.teamjegl.ai.agent.lifecycle.AgentService
import com.github.teamjegl.ai.agent.lifecycle.KillSwitchService
import com.github.teamjegl.ai.agent.lifecycle.Registration
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AgentTestBeans::class)
class AdminAuditAndAtomicityTest
    @Autowired
    constructor(
        private val agents: AgentService,
        private val killSwitches: KillSwitchService,
        private val audit: AdminAudit,
        private val clock: TestClock,
        private val db: JdbcClient,
    ) {
        private val ids = UuidV7Generator()
        private val admin = ids.next()
        private val approver = ids.next()
        private val releaser = ids.next()
        private val accounts = AgentTestProperties.accounts()
        private val migratorDb = AgentTestProperties.migratorJdbc()

        @BeforeEach
        fun setup() {
            clock.now = Instant.now()
        }

        @AfterEach
        fun cleanup() {
            dropAuditFailureTrigger()
            if (killSwitches.global().engaged) {
                val request = killSwitches.requestGlobalRelease("INCIDENT_RESOLVED", AuditContext(admin))
                killSwitches.approveRelease(request.id, AuditContext(approver))
                killSwitches.releaseGlobal("INCIDENT_RESOLVED", request.id, AuditContext(releaser))
            }
        }

        @Test
        fun `kill switch mutations roll back atomically when admin audit insert fails`() {
            val now = clock.now
            val agent = agents.register(Registration(AgentTestProperties.provisionedUser(), 1, now.minusSeconds(60), now.plusSeconds(3600)))
            val beforeGlobal = killSwitches.global()

            // 1. Engage global & agent roll back when audit insert fails.
            installAuditFailureTrigger()
            try {
                assertThatThrownBy {
                    killSwitches.engageGlobal("INCIDENT", AuditContext(admin))
                }.isInstanceOf(DataAccessException::class.java)
                assertThat(killSwitches.global().engaged).isFalse()
                assertThat(killSwitches.global().generation).isEqualTo(beforeGlobal.generation)

                assertThatThrownBy {
                    killSwitches.engageAgent(agent.id, "ABUSE_REPORT", AuditContext(admin))
                }.isInstanceOf(DataAccessException::class.java)
                val reloaded = agents.get(agent.id)
                assertThat(reloaded.killSwitchEngaged).isFalse()
                assertThat(reloaded.killSwitchGeneration).isEqualTo(0)
            } finally {
                dropAuditFailureTrigger()
            }

            // 2. Engage succeeds, then request/approve/release each roll back atomically when audit fails.
            killSwitches.engageGlobal("INCIDENT", AuditContext(admin))
            installAuditFailureTrigger()
            try {
                val countBeforeRequest = approvalCount()
                assertThatThrownBy {
                    killSwitches.requestGlobalRelease("INCIDENT_RESOLVED", AuditContext(admin))
                }.isInstanceOf(DataAccessException::class.java)
                assertThat(approvalCount()).isEqualTo(countBeforeRequest)
            } finally {
                dropAuditFailureTrigger()
            }

            val approval = killSwitches.requestGlobalRelease("INCIDENT_RESOLVED", AuditContext(admin))
            installAuditFailureTrigger()
            try {
                assertThatThrownBy {
                    killSwitches.approveRelease(approval.id, AuditContext(approver))
                }.isInstanceOf(DataAccessException::class.java)
                assertThat(approvalStatus(approval.id)).isEqualTo("PENDING")
            } finally {
                dropAuditFailureTrigger()
            }

            killSwitches.approveRelease(approval.id, AuditContext(approver))
            installAuditFailureTrigger()
            try {
                assertThatThrownBy {
                    killSwitches.releaseGlobal("INCIDENT_RESOLVED", approval.id, AuditContext(releaser))
                }.isInstanceOf(DataAccessException::class.java)
                assertThat(killSwitches.global().engaged).isTrue()
                assertThat(approvalStatus(approval.id)).isEqualTo("APPROVED")
            } finally {
                dropAuditFailureTrigger()
            }
        }

        @Test
        fun `ai_admin_audit blocks UPDATE, DELETE and TRUNCATE for owner and app roles`() {
            val realNow = Instant.now()
            val row91d = insertAuditRow(realNow.minus(Duration.ofDays(91)), "OLD_91D")

            // Table owner (ai_agent_migrator): UPDATE, DELETE (>90d), TRUNCATE all fail via DB triggers.
            assertThatThrownBy {
                migratorDb.sql("UPDATE ai_admin_audit SET reason_code = 'TAMPERED' WHERE id = :id").param("id", row91d).update()
            }.isInstanceOf(DataAccessException::class.java)
            assertThatThrownBy {
                migratorDb.sql("DELETE FROM ai_admin_audit WHERE id = :id").param("id", row91d).update()
            }.isInstanceOf(DataAccessException::class.java)
            assertThatThrownBy {
                migratorDb.sql("TRUNCATE ai_admin_audit").update()
            }.isInstanceOf(DataAccessException::class.java)

            // Runtime app login (ai_agent_app_login): INSERT succeeds; UPDATE, DELETE (>90d), TRUNCATE, SET ROLE purger all fail.
            val appInserted = ids.next()
            assertThat(insertAuditRowVia(db, appInserted, realNow, "APP_INSERT")).isEqualTo(1)
            assertThatThrownBy {
                db.sql("UPDATE ai_admin_audit SET reason_code = 'X' WHERE id = :id").param("id", appInserted).update()
            }.isInstanceOf(DataAccessException::class.java)
            assertThatThrownBy {
                db.sql("DELETE FROM ai_admin_audit WHERE id = :id").param("id", row91d).update()
            }.isInstanceOf(DataAccessException::class.java)
            assertThatThrownBy {
                db.sql("TRUNCATE ai_admin_audit").update()
            }.isInstanceOf(DataAccessException::class.java)
            assertThatThrownBy {
                db.sql("SET ROLE ai_agent_audit_purger").update()
            }.isInstanceOf(DataAccessException::class.java)
            assertThat(auditExists(appInserted)).isTrue()
        }

        @Test
        fun `ai_admin_audit allows DELETE only for ai_agent_audit_purger on rows older than 90 days`() {
            val realNow = Instant.now()
            val row91d = insertAuditRow(realNow.minus(Duration.ofDays(91)), "OLD_91D")
            val row89d = insertAuditRow(realNow.minus(Duration.ofDays(89)), "KEEP_89D")

            // Unconfigured purge credentials fail closed (returns 0, deletes nothing).
            assertThat(audit.purge()).isZero()
            assertThat(auditExists(row91d)).isTrue()

            // Dedicated purger role: INSERT, UPDATE, TRUNCATE, and DELETE on <=90d (89d) all fail.
            val purgerDs = DriverManagerDataSource(accounts.url, accounts.purgerUser, accounts.purgerPassword)
            val purgerJdbc = JdbcClient.create(purgerDs)
            val purgerTx = TransactionTemplate(DataSourceTransactionManager(purgerDs))
            assertThatThrownBy {
                purgerTx.executeWithoutResult {
                    purgerJdbc.sql("SET LOCAL ROLE ai_agent_audit_purger").update()
                    insertAuditRowVia(purgerJdbc, ids.next(), realNow, "PURGER_INSERT")
                }
            }.isInstanceOf(DataAccessException::class.java)
            assertThatThrownBy {
                purgerTx.executeWithoutResult {
                    purgerJdbc.sql("SET LOCAL ROLE ai_agent_audit_purger").update()
                    purgerJdbc.sql("UPDATE ai_admin_audit SET reason_code = 'X' WHERE id = :id").param("id", row91d).update()
                }
            }.isInstanceOf(DataAccessException::class.java)
            assertThatThrownBy {
                purgerTx.executeWithoutResult {
                    purgerJdbc.sql("SET LOCAL ROLE ai_agent_audit_purger").update()
                    purgerJdbc.sql("TRUNCATE ai_admin_audit").update()
                }
            }.isInstanceOf(DataAccessException::class.java)
            assertThatThrownBy {
                purgerTx.executeWithoutResult {
                    purgerJdbc.sql("SET LOCAL ROLE ai_agent_audit_purger").update()
                    purgerJdbc.sql("DELETE FROM ai_admin_audit WHERE id = :id").param("id", row89d).update()
                }
            }.isInstanceOf(DataAccessException::class.java)

            // AdminAudit.purge() with dedicated purger credentials deletes >90d row and keeps 89d row.
            clock.now = realNow
            val configuredPurger =
                AdminAudit(
                    jdbc = db,
                    clock = clock,
                    properties =
                        AgentProperties(
                            security = AgentProperties.Security(issuer = "http://issuer.invalid"),
                            audit =
                                AgentProperties.Audit(
                                    retention = Duration.ofDays(90),
                                    purge =
                                        AgentProperties.Audit.Purge(
                                            username = accounts.purgerUser,
                                            password = accounts.purgerPassword,
                                        ),
                                ),
                        ),
                    primaryUrl = accounts.url,
                )
            assertThat(configuredPurger.purge()).isGreaterThanOrEqualTo(1)
            assertThat(auditExists(row91d)).isFalse()
            assertThat(auditExists(row89d)).isTrue()
        }

        private fun installAuditFailureTrigger() {
            migratorDb
                .sql(
                    """
                    CREATE OR REPLACE FUNCTION test_fail_admin_audit_insert() RETURNS trigger AS $$
                    BEGIN
                        RAISE EXCEPTION 'simulated admin audit insert failure';
                    END;
                    $$ LANGUAGE plpgsql;
                    """.trimIndent(),
                ).update()
            migratorDb
                .sql(
                    """
                    CREATE TRIGGER test_fail_admin_audit_insert
                        BEFORE INSERT ON ai_admin_audit
                        FOR EACH ROW EXECUTE FUNCTION test_fail_admin_audit_insert();
                    """.trimIndent(),
                ).update()
        }

        private fun dropAuditFailureTrigger() {
            migratorDb.sql("DROP TRIGGER IF EXISTS test_fail_admin_audit_insert ON ai_admin_audit").update()
            migratorDb.sql("DROP FUNCTION IF EXISTS test_fail_admin_audit_insert()").update()
        }

        private fun insertAuditRow(
            occurredAt: Instant,
            reasonCode: String,
        ): UUID {
            val id = ids.next()
            insertAuditRowVia(db, id, occurredAt, reasonCode)
            return id
        }

        private fun insertAuditRowVia(
            client: JdbcClient,
            id: UUID,
            occurredAt: Instant,
            reasonCode: String,
        ): Int {
            val reqId = ids.next()
            return client
                .sql(
                    """
                    INSERT INTO ai_admin_audit (
                        id, occurred_at, actor_type, actor_id, action, target_namespace, target_type,
                        target_id, reason_code, request_id, correlation_id
                    ) VALUES (
                        :id, :at, 'USER', :actor, 'GLOBAL_KILL_SWITCH_ENGAGED', 'ai', 'kill-switch',
                        'global', :reason, :req, :req
                    )
                    """.trimIndent(),
                ).param("id", id)
                .param("at", occurredAt.atOffset(ZoneOffset.UTC))
                .param("actor", admin)
                .param("reason", reasonCode)
                .param("req", reqId)
                .update()
        }

        private fun auditExists(id: UUID): Boolean =
            db
                .sql("SELECT COUNT(*) FROM ai_admin_audit WHERE id = :id")
                .param("id", id)
                .query(Long::class.java)
                .single() == 1L

        private fun approvalCount(): Long = db.sql("SELECT COUNT(*) FROM ai_kill_switch_release_approval").query(Long::class.java).single()

        private fun approvalStatus(id: UUID): String =
            db
                .sql("SELECT status FROM ai_kill_switch_release_approval WHERE id = :id")
                .param("id", id)
                .query(String::class.java)
                .single()

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = AgentTestProperties.register(registry)
        }
    }
