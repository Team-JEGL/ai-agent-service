package com.github.teamjegl.ai.gateway.inference

import com.github.teamjegl.ai.gateway.provider.TokenUsage
import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Per-attempt usage and cost. The mock records zero cost with no currency and no reservation. */
data class Attempt(
    val inferenceId: UUID?,
    val callerClientId: String,
    val agentId: UUID,
    val taskId: UUID,
    val featureKey: String,
    val provider: String,
    val modelId: String,
    val outcome: String,
    val startedAt: Instant,
    val finishedAt: Instant,
    val usage: TokenUsage?,
)

@Repository
class UsageMeter(
    private val jdbc: JdbcClient,
) {
    private val ids = UuidV7Generator()

    fun record(attempt: Attempt) {
        val usage = attempt.usage
        jdbc
            .sql(
                """
                INSERT INTO inference_attempt (attempt_id, inference_id, caller_client_id, agent_id, task_id,
                    feature_key, provider, model_id, outcome, started_at, finished_at, input_tokens, output_tokens,
                    cached_input_tokens, reasoning_tokens, cost_state, cost_amount_minor)
                VALUES (:id, :inference, :caller, :agent, :task, :feature, :provider, :model, :outcome, :started,
                    :finished, :input, :output, :cached, :reasoning, 'NONE', 0)
                """.trimIndent(),
            ).param("id", ids.next())
            .param("inference", attempt.inferenceId)
            .param("caller", attempt.callerClientId)
            .param("agent", attempt.agentId)
            .param("task", attempt.taskId)
            .param("feature", attempt.featureKey)
            .param("provider", attempt.provider)
            .param("model", attempt.modelId)
            .param("outcome", attempt.outcome)
            .param("started", attempt.startedAt.atOffset(ZoneOffset.UTC))
            .param("finished", attempt.finishedAt.atOffset(ZoneOffset.UTC))
            .param("input", usage?.inputTokens ?: 0)
            .param("output", usage?.outputTokens ?: 0)
            .param("cached", usage?.cachedInputTokens ?: 0)
            .param("reasoning", usage?.reasoningTokens ?: 0)
            .update()
    }
}
