package com.github.teamjegl.ai.agent.audit

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.common.core.UuidV7Generator
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** V41-C2 admin audit entry. Only server-validated codes and opaque IDs; never free-form user input. */
data class AdminAuditEntry(
    val actorType: String = "USER",
    val actorId: UUID,
    val action: String,
    val targetNamespace: String,
    val targetType: String,
    val targetId: String,
    val reasonCode: String,
    val beforeState: String? = null,
    val afterState: String? = null,
    val approvalRef: UUID? = null,
    val requestedBy: UUID? = null,
    val approvedBy: UUID? = null,
    val generation: Long? = null,
    val requestId: UUID? = null,
    val correlationId: UUID? = null,
)

/** Request-scoped audit metadata extracted at the HTTP boundary (V41-C2). */
data class AuditContext(
    val actorId: UUID,
    val requestId: UUID? = null,
    val correlationId: UUID? = null,
)

/**
 * Append-only admin audit store.
 * [record] participates in the caller's active Spring transaction so domain mutations and audit rows
 * commit or roll back atomically.
 * [purge] runs exclusively over a dedicated purger DataSource as `ai_agent_audit_purger` and fails
 * closed when purger credentials are unconfigured.
 */
@Component
class AdminAudit(
    private val jdbc: JdbcClient,
    private val clock: Clock,
    private val properties: AgentProperties,
    @Value("\${spring.datasource.url:}") private val primaryUrl: String = "",
) {
    private val ids = UuidV7Generator()
    private val log = LoggerFactory.getLogger(javaClass)

    fun record(entry: AdminAuditEntry): UUID {
        val id = ids.next()
        val requestId = entry.requestId ?: ids.next()
        val correlationId = entry.correlationId ?: requestId
        jdbc
            .sql(
                """
                INSERT INTO ai_admin_audit (
                    id, occurred_at, actor_type, actor_id, action, target_namespace, target_type,
                    target_id, reason_code, before_state, after_state, approval_ref, requested_by,
                    approved_by, generation, request_id, correlation_id
                ) VALUES (
                    :id, :occurredAt, :actorType, :actorId, :action, :targetNamespace, :targetType,
                    :targetId, :reasonCode, :beforeState, :afterState, :approvalRef, :requestedBy,
                    :approvedBy, :generation, :requestId, :correlationId
                )
                """.trimIndent(),
            ).param("id", id)
            .param("occurredAt", Instant.now(clock).atOffset(ZoneOffset.UTC))
            .param("actorType", entry.actorType)
            .param("actorId", entry.actorId)
            .param("action", entry.action)
            .param("targetNamespace", entry.targetNamespace)
            .param("targetType", entry.targetType)
            .param("targetId", entry.targetId)
            .param("reasonCode", entry.reasonCode)
            .param("beforeState", entry.beforeState)
            .param("afterState", entry.afterState)
            .param("approvalRef", entry.approvalRef)
            .param("requestedBy", entry.requestedBy)
            .param("approvedBy", entry.approvedBy)
            .param("generation", entry.generation)
            .param("requestId", requestId)
            .param("correlationId", correlationId)
            .update()
        return id
    }

    /** Deletes expired audit rows (> retention, DB floor 90 days) via dedicated purger credentials. */
    @Scheduled(cron = "\${ai.agent.audit.purge-cron:0 17 3 * * *}", zone = "UTC")
    fun purge(): Int {
        val purgeConfig = properties.audit.purge
        val url = purgeConfig.url.ifBlank { primaryUrl }
        if (purgeConfig.username.isBlank() || url.isBlank()) {
            log.warn("Admin audit purge skipped: dedicated purge datasource credentials are not configured")
            return 0
        }
        val purgeDataSource = DriverManagerDataSource(url, purgeConfig.username, purgeConfig.password)
        val purgeJdbc = JdbcClient.create(purgeDataSource)
        val purgeTx = TransactionTemplate(DataSourceTransactionManager(purgeDataSource))
        val cutoff = Instant.now(clock).minus(properties.audit.retention)
        val deleted =
            purgeTx.execute {
                purgeJdbc.sql("SET LOCAL ROLE ai_agent_audit_purger").update()
                purgeJdbc
                    .sql("DELETE FROM ai_admin_audit WHERE occurred_at < :cutoff")
                    .param("cutoff", cutoff.atOffset(ZoneOffset.UTC))
                    .update()
            }
        log.info("Purged {} admin audit rows older than {}", deleted, cutoff)
        return deleted
    }
}
