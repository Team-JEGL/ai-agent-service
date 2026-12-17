package com.github.teamjegl.ai.gateway.quota

import com.github.teamjegl.ai.gateway.GatewayProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/** A held concurrency slot and its acquired rate-limit buckets. Release it when the execution ends. */
data class Slot(
    val agentId: UUID,
    val slot: Int,
    val holder: UUID,
    val window: Instant? = null,
    val buckets: List<String> = emptyList(),
)

sealed interface QuotaDecision {
    data class Granted(
        val slot: Slot,
    ) : QuotaDecision

    data class Rejected(
        val reason: String,
        val retryAfterSeconds: Long,
    ) : QuotaDecision
}

/**
 * Applies D-V41-28 limits before the provider is called. Slots and counters live in PostgreSQL,
 * so concurrent requests on several instances cannot exceed the limits.
 */
@Component
class QuotaGuard(
    private val jdbc: JdbcClient,
    private val properties: GatewayProperties,
) {
    @Suppress("ReturnCount")
    fun acquire(
        agentId: UUID,
        callerClientId: String,
        featureKey: String,
        now: Instant,
        lease: Duration,
    ): QuotaDecision {
        val limits = properties.limits
        val slot =
            acquireSlot(agentId, now, lease, limits.concurrencyPerAgent)
                ?: return QuotaDecision.Rejected("CONCURRENCY_LIMIT", 1)
        val buckets =
            listOf(
                "agent:$agentId" to limits.perAgentPerMinute,
                "caller:$callerClientId" to limits.perCallerPerMinute,
                "feature:$featureKey" to limits.perFeaturePerMinute,
            )
        val window = now.truncatedTo(ChronoUnit.MINUTES)
        val taken = mutableListOf<String>()
        for ((bucket, limit) in buckets) {
            if (!increment(bucket, window, limit)) {
                taken.forEach { decrement(it, window) }
                release(slot)
                val retryAfter = Duration.between(now, window.plus(1, ChronoUnit.MINUTES)).toSeconds().coerceAtLeast(1)
                return QuotaDecision.Rejected("RATE_LIMIT", retryAfter)
            }
            taken += bucket
        }
        return QuotaDecision.Granted(slot.copy(window = window, buckets = taken.toList()))
    }

    /** Refunds acquired rate-limit increments when execution aborts before the provider starts. */
    fun refund(slot: Slot) {
        val window = slot.window ?: return
        slot.buckets.forEach { decrement(it, window) }
    }

    fun release(slot: Slot) {
        jdbc
            .sql("DELETE FROM inference_slot WHERE agent_id = :agent AND slot = :slot AND holder = :holder")
            .param("agent", slot.agentId)
            .param("slot", slot.slot)
            .param("holder", slot.holder)
            .update()
    }

    fun purgeWindows(before: Instant): Int =
        jdbc
            .sql("DELETE FROM inference_rate_window WHERE window_start < :before")
            .param("before", before.atOffset(ZoneOffset.UTC))
            .update()

    private fun acquireSlot(
        agentId: UUID,
        now: Instant,
        lease: Duration,
        capacity: Int,
    ): Slot? {
        val holder = UUID.randomUUID()
        for (index in 0 until capacity) {
            val acquired =
                jdbc
                    .sql(
                        """
                        INSERT INTO inference_slot AS current (agent_id, slot, holder, lease_expires_at)
                        VALUES (:agent, :slot, :holder, :expires)
                        ON CONFLICT (agent_id, slot) DO UPDATE
                        SET holder = EXCLUDED.holder, lease_expires_at = EXCLUDED.lease_expires_at
                        WHERE current.lease_expires_at <= :now
                        """.trimIndent(),
                    ).param("agent", agentId)
                    .param("slot", index)
                    .param("holder", holder)
                    .param("expires", (now + lease).atOffset(ZoneOffset.UTC))
                    .param("now", now.atOffset(ZoneOffset.UTC))
                    .update() == 1
            if (acquired) return Slot(agentId, index, holder)
        }
        return null
    }

    private fun increment(
        bucket: String,
        window: Instant,
        limit: Int,
    ): Boolean =
        limit > 0 &&
            jdbc
                .sql(
                    """
                    INSERT INTO inference_rate_window AS current (bucket, window_start, calls)
                    VALUES (:bucket, :window, 1)
                    ON CONFLICT (bucket, window_start) DO UPDATE SET calls = current.calls + 1
                    WHERE current.calls < :limit
                    """.trimIndent(),
                ).param("bucket", bucket)
                .param("window", window.atOffset(ZoneOffset.UTC))
                .param("limit", limit)
                .update() == 1

    private fun decrement(
        bucket: String,
        window: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE inference_rate_window SET calls = calls - 1
                WHERE bucket = :bucket AND window_start = :window AND calls > 0
                """.trimIndent(),
            ).param("bucket", bucket)
            .param("window", window.atOffset(ZoneOffset.UTC))
            .update()
    }
}
