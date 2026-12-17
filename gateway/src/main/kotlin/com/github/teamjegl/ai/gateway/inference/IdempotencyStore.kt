package com.github.teamjegl.ai.gateway.inference

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** The stored state of one idempotency key. */
sealed interface KeyState {
    val requestHash: String

    data class InProgress(
        override val requestHash: String,
    ) : KeyState

    data class Completed(
        override val requestHash: String,
        val status: Int,
        val body: String,
    ) : KeyState
}

data class KeyRef(
    val callerClientId: String,
    val operation: String,
    val key: UUID,
)

@Repository
class IdempotencyStore(
    private val jdbc: JdbcClient,
) {
    /** The live state of [ref] at [now], or null when absent or past retention. */
    fun find(
        ref: KeyRef,
        now: Instant,
    ): KeyState? =
        jdbc
            .sql(
                """
                SELECT request_hash, state, response_status, response_body FROM inference_idempotency
                WHERE caller_client_id = :caller AND operation = :operation AND idempotency_key = :key
                  AND expires_at > :now
                """.trimIndent(),
            ).keyParams(ref, now)
            .query { row, _ ->
                val hash = row.getString("request_hash")
                if (row.getString("state") == "COMPLETED") {
                    KeyState.Completed(hash, row.getInt("response_status"), row.getString("response_body"))
                } else {
                    KeyState.InProgress(hash)
                }
            }.optional()
            .orElse(null)

    /** Claims [ref] for one execution. Returns false when another live record holds the key. */
    fun claim(
        ref: KeyRef,
        requestHash: String,
        now: Instant,
        retention: Duration,
    ): Boolean =
        jdbc
            .sql(
                """
                INSERT INTO inference_idempotency AS existing
                    (caller_client_id, operation, idempotency_key, request_hash, state, created_at, expires_at)
                VALUES (:caller, :operation, :key, :hash, 'IN_PROGRESS', :now, :expires)
                ON CONFLICT (caller_client_id, operation, idempotency_key) DO UPDATE
                SET request_hash = EXCLUDED.request_hash, state = 'IN_PROGRESS', response_status = NULL,
                    response_body = NULL, inference_id = NULL, created_at = EXCLUDED.created_at,
                    completed_at = NULL, expires_at = EXCLUDED.expires_at
                WHERE existing.expires_at <= :now
                """.trimIndent(),
            ).keyParams(ref, now)
            .param("hash", requestHash)
            .param("expires", (now + retention).atOffset(ZoneOffset.UTC))
            .update() == 1

    /** Stores the final status and body. Replays reproduce exactly this response. */
    fun complete(
        ref: KeyRef,
        status: Int,
        body: String,
        inferenceId: UUID?,
        now: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE inference_idempotency
                SET state = 'COMPLETED', response_status = :status, response_body = :body,
                    inference_id = :inference, completed_at = :now
                WHERE caller_client_id = :caller AND operation = :operation AND idempotency_key = :key
                  AND state = 'IN_PROGRESS'
                """.trimIndent(),
            ).keyParams(ref, now)
            .param("status", status)
            .param("body", body)
            .param("inference", inferenceId)
            .update()
    }

    /** Drops an unfinished claim whose result is known not to exist (rejected or provider not invoked). */
    fun release(ref: KeyRef) {
        jdbc
            .sql(
                """
                DELETE FROM inference_idempotency
                WHERE caller_client_id = :caller AND operation = :operation AND idempotency_key = :key
                  AND state = 'IN_PROGRESS'
                """.trimIndent(),
            ).param("caller", ref.callerClientId)
            .param("operation", ref.operation)
            .param("key", ref.key)
            .update()
    }

    fun purgeExpired(now: Instant): Int =
        jdbc
            .sql("DELETE FROM inference_idempotency WHERE expires_at <= :now")
            .param("now", now.atOffset(ZoneOffset.UTC))
            .update()

    private fun JdbcClient.StatementSpec.keyParams(
        ref: KeyRef,
        now: Instant,
    ) = param("caller", ref.callerClientId)
        .param("operation", ref.operation)
        .param("key", ref.key)
        .param("now", now.atOffset(ZoneOffset.UTC))
}
