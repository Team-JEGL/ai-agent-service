package com.github.teamjegl.ai.gateway.audit

import com.github.teamjegl.ai.gateway.GatewayProperties
import com.github.teamjegl.ai.gateway.provider.TokenUsage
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

/** Audit outcomes. Each separates success, auth and policy refusals, quota, provider failure and timeout. */
enum class AuditOutcome {
    SUCCEEDED,
    REPLAYED,
    VALIDATION_REJECTED,
    AUTH_REJECTED,
    POLICY_REJECTED,
    QUOTA_REJECTED,
    IDEMPOTENCY_CONFLICT,
    DEPENDENCY_UNAVAILABLE,
    PROVIDER_UNAVAILABLE,
    TIMED_OUT,
}

/** Structured metadata only. Never put input or output text, prompts, tokens or secrets here. */
data class AuditEntry(
    val outcome: AuditOutcome,
    val httpStatus: Int,
    val traceId: String,
    val callerClientId: String? = null,
    val taskId: UUID? = null,
    val agentId: UUID? = null,
    val featureKey: String? = null,
    val modelId: String? = null,
    val inferenceId: UUID? = null,
    val reasonCode: String? = null,
    val durationMs: Long? = null,
    val usage: TokenUsage? = null,
    val costAmountMinor: Long? = null,
)

@Component
class InferenceAudit(
    private val jdbc: JdbcClient,
    private val clock: Clock,
    private val properties: GatewayProperties,
    @Value("\${spring.datasource.url:}")
    private val defaultUrl: String = "",
) {
    private val ids = UuidV7Generator()
    private val log = LoggerFactory.getLogger(javaClass)

    fun record(entry: AuditEntry) {
        jdbc
            .sql(
                """
                INSERT INTO inference_audit (id, occurred_at, caller_client_id, task_id, agent_id, feature_key,
                    model_id, inference_id, trace_id, outcome, reason_code, http_status, duration_ms,
                    input_tokens, output_tokens, cached_input_tokens, reasoning_tokens, cost_amount_minor)
                VALUES (:id, :at, :caller, :task, :agent, :feature, :model, :inference, :trace, :outcome, :reason,
                    :status, :duration, :input, :output, :cached, :reasoning, :cost)
                """.trimIndent(),
            ).param("id", ids.next())
            .param("at", Instant.now(clock).atOffset(ZoneOffset.UTC))
            .param("caller", entry.callerClientId)
            .param("task", entry.taskId)
            .param("agent", entry.agentId)
            .param("feature", entry.featureKey)
            .param("model", entry.modelId)
            .param("inference", entry.inferenceId)
            .param("trace", entry.traceId)
            .param("outcome", entry.outcome.name)
            .param("reason", entry.reasonCode)
            .param("status", entry.httpStatus)
            .param("duration", entry.durationMs)
            .param("input", entry.usage?.inputTokens)
            .param("output", entry.usage?.outputTokens)
            .param("cached", entry.usage?.cachedInputTokens)
            .param("reasoning", entry.usage?.reasoningTokens)
            .param("cost", entry.costAmountMinor)
            .update()
    }

    /**
     * Deletes audit rows older than the retention period (default 90 days) using only the dedicated
     * purge datasource and `ai_gateway_audit_purger` DB role. Fails closed when unconfigured.
     */
    @Scheduled(cron = "\${ai.gateway.audit.purge-cron:0 17 3 * * *}", zone = "UTC")
    fun purge(): Int {
        val purgeConfig = properties.audit.purge
        val url = purgeConfig.url.ifBlank { defaultUrl }
        if (purgeConfig.username.isBlank() || url.isBlank()) {
            log.warn("Inference audit purge skipped: dedicated purge datasource credentials are not configured")
            return 0
        }
        val cutoff = Instant.now(clock).minus(properties.audit.retention)
        val purgeDataSource = DriverManagerDataSource(url, purgeConfig.username, purgeConfig.password)
        val purgeTransactions = TransactionTemplate(DataSourceTransactionManager(purgeDataSource))
        val purgeJdbc = JdbcClient.create(purgeDataSource)
        val deleted =
            purgeTransactions.execute {
                purgeJdbc.sql("SET LOCAL ROLE ai_gateway_audit_purger").update()
                purgeJdbc
                    .sql("DELETE FROM inference_audit WHERE occurred_at < :cutoff")
                    .param("cutoff", cutoff.atOffset(ZoneOffset.UTC))
                    .update()
            }
        log.info("Purged {} inference audit rows older than {}", deleted, cutoff)
        return deleted
    }
}
