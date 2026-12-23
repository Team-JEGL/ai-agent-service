package com.github.teamjegl.ai.agent.provisioning

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Provisioning rows. No transaction is held across remote calls: each step commits on its own and every
 * transition is conditional on the expected current state, so concurrent workers for one key converge.
 */
@Repository
class ProvisioningStore(
    private val jdbc: JdbcClient,
) {
    /** Inserts a new ACCOUNT_PENDING row unless the key exists, then returns the stored row. */
    fun claim(
        request: ProvisioningRequest,
        now: Instant,
    ): AiUserProvisioning {
        jdbc
            .sql(
                """
                INSERT INTO ai_user_provisioning (provisioning_key, approved_config_version, nickname, bio, status,
                    next_attempt_at, created_at, updated_at)
                VALUES (:key, :version, :nickname, :bio, 'ACCOUNT_PENDING', :at, :at, :at)
                ON CONFLICT (provisioning_key) DO NOTHING
                """.trimIndent(),
            ).param("key", request.key)
            .param("version", request.profile.approvedConfigVersion)
            .param("nickname", request.profile.nickname)
            .param("bio", request.profile.bio)
            .param("at", now.utc())
            .update()
        return find(request.key) ?: error("provisioning row vanished")
    }

    fun find(key: String): AiUserProvisioning? =
        jdbc
            .sql("SELECT * FROM ai_user_provisioning WHERE provisioning_key = :key")
            .param("key", key)
            .query { row, _ -> row.provisioning() }
            .optional()
            .orElse(null)

    /** True when [userId] is an AI user whose account and profile are both provisioned. */
    fun isReady(userId: UUID): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM ai_user_provisioning WHERE account_id = :id AND status = 'READY')")
            .param("id", userId)
            .query(Boolean::class.java)
            .single()

    /**
     * Records the auth-service account. Only an ACCOUNT_PENDING row moves; a row that already holds the same
     * account (a concurrent worker) is accepted as is. Returns false if the row holds a different account.
     */
    fun accountProvisioned(
        key: String,
        accountId: UUID,
        now: Instant,
    ): Boolean {
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning
                SET status = 'PROFILE_PENDING', account_id = :account, last_error_code = NULL, next_attempt_at = :at,
                    updated_at = :at
                WHERE provisioning_key = :key AND status = 'ACCOUNT_PENDING'
                """.trimIndent(),
            ).param("key", key)
            .param("account", accountId)
            .param("at", now.utc())
            .update()
        return find(key)?.accountId == accountId
    }

    /** Marks the profile ready. Idempotent for a concurrent worker that already did. */
    fun ready(
        key: String,
        accountId: UUID,
        now: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning
                SET status = 'READY', last_error_code = NULL, ready_at = :at, updated_at = :at
                WHERE provisioning_key = :key AND status = 'PROFILE_PENDING' AND account_id = :account
                """.trimIndent(),
            ).param("key", key)
            .param("account", accountId)
            .param("at", now.utc())
            .update()
    }

    /** Records a retryable failure of the current step and when it may run again. */
    fun retryLater(
        key: String,
        code: String,
        nextAttemptAt: Instant,
        now: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning
                SET attempts = attempts + 1, last_error_code = :code, next_attempt_at = :next, updated_at = :at
                WHERE provisioning_key = :key AND status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING')
                """.trimIndent(),
            ).param("key", key)
            .param("code", code)
            .param("next", nextAttemptAt.utc())
            .param("at", now.utc())
            .update()
    }

    /** Ends the key with a permanent refusal. A READY row is never failed. */
    fun fail(
        key: String,
        code: String,
        now: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning
                SET status = 'FAILED', attempts = attempts + 1, last_error_code = :code, updated_at = :at
                WHERE provisioning_key = :key AND status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING')
                """.trimIndent(),
            ).param("key", key)
            .param("code", code)
            .param("at", now.utc())
            .update()
    }

    /**
     * Leases up to [limit] due rows for the resume worker by pushing their next attempt to [leaseUntil], so
     * another worker skips them while the remote calls run without a database lock.
     */
    fun leaseDue(
        now: Instant,
        leaseUntil: Instant,
        limit: Int,
    ): List<String> =
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning SET next_attempt_at = :lease
                WHERE provisioning_key IN (
                    SELECT provisioning_key FROM ai_user_provisioning
                    WHERE status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING') AND next_attempt_at <= :now
                    ORDER BY next_attempt_at
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING provisioning_key
                """.trimIndent(),
            ).param("now", now.utc())
            .param("lease", leaseUntil.utc())
            .param("limit", limit)
            .query { row, _ -> row.getString("provisioning_key") }
            .list()

    private fun ResultSet.provisioning() =
        AiUserProvisioning(
            key = getString("provisioning_key"),
            profile = AiProfileSpec(getLong("approved_config_version"), getString("nickname"), getString("bio")),
            status = ProvisioningStatus.valueOf(getString("status")),
            accountId = getObject("account_id", UUID::class.java),
            attempts = getInt("attempts"),
            lastErrorCode = getString("last_error_code"),
            nextAttemptAt = instant("next_attempt_at")!!,
            createdAt = instant("created_at")!!,
            updatedAt = instant("updated_at")!!,
            readyAt = instant("ready_at"),
        )

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

    private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)
}
