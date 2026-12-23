package com.github.teamjegl.ai.agent.provisioning

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The stored row after [ProvisioningStore.claim]; [leased] is true when the caller now holds its lease. */
data class Claim(
    val row: AiUserProvisioning,
    val leased: Boolean,
)

/**
 * Provisioning rows. No transaction is held across remote calls. Instead a caller works on a row only while it
 * holds the row's lease (`lease_token`, `leased_until`): [claim] and [leaseNext] take it, [renew] extends it before
 * each remote step, and every transition requires it and reports whether it still held. A caller whose lease
 * expired and was taken over therefore stops instead of writing over the new owner's state.
 */
@Repository
class ProvisioningStore(
    private val jdbc: JdbcClient,
) {
    /**
     * Inserts a new ACCOUNT_PENDING row leased to [token], or leases the existing pending row with the same profile
     * when no other caller holds it — whatever its retry schedule or 403 count, so an operator can always resume a
     * key. A READY, FAILED or differently-profiled row, or one leased by someone else, is returned unleased.
     */
    fun claim(
        request: ProvisioningRequest,
        token: UUID,
        now: Instant,
        leaseUntil: Instant,
    ): Claim {
        val leased =
            jdbc
                .sql(
                    """
                    INSERT INTO ai_user_provisioning AS p (provisioning_key, approved_config_version, nickname, bio,
                        status, next_attempt_at, lease_token, leased_until, created_at, updated_at)
                    VALUES (:key, :version, :nickname, :bio, 'ACCOUNT_PENDING', :at, :token, :lease, :at, :at)
                    ON CONFLICT (provisioning_key) DO UPDATE SET lease_token = :token, leased_until = :lease
                    WHERE p.status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING')
                        AND (p.leased_until IS NULL OR p.leased_until <= :at)
                        AND p.approved_config_version = EXCLUDED.approved_config_version
                        AND p.nickname = EXCLUDED.nickname
                        AND p.bio IS NOT DISTINCT FROM EXCLUDED.bio
                    """.trimIndent(),
                ).param("key", request.key)
                .param("version", request.profile.approvedConfigVersion)
                .param("nickname", request.profile.nickname)
                .param("bio", request.profile.bio)
                .param("token", token)
                .param("at", now.utc())
                .param("lease", leaseUntil.utc())
                .update() == 1
        return Claim(find(request.key) ?: error("provisioning row vanished"), leased)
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
     * Extends the lease of [token] to [leaseUntil]. False when another caller took the row over (or it is no
     * longer pending): the caller must not start another remote step.
     */
    fun renew(
        key: String,
        token: UUID,
        leaseUntil: Instant,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning SET leased_until = :lease
                WHERE provisioning_key = :key AND lease_token = :token AND status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING')
                """.trimIndent(),
            ).param("key", key)
            .param("token", token)
            .param("lease", leaseUntil.utc())
            .update() == 1

    /** Gives the lease of [token] up without changing anything else. A no-op once it has ended or passed on. */
    fun release(
        key: String,
        token: UUID,
    ) {
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning SET lease_token = NULL, leased_until = NULL
                WHERE provisioning_key = :key AND lease_token = :token
                """.trimIndent(),
            ).param("key", key)
            .param("token", token)
            .update()
    }

    /**
     * Records the auth-service account and keeps the lease for the profile step. False when [token] no longer
     * holds an ACCOUNT_PENDING row.
     */
    fun accountProvisioned(
        key: String,
        token: UUID,
        accountId: UUID,
        now: Instant,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning
                SET status = 'PROFILE_PENDING', account_id = :account, last_error_code = NULL, forbidden_streak = 0,
                    updated_at = :at
                WHERE provisioning_key = :key AND lease_token = :token AND status = 'ACCOUNT_PENDING'
                """.trimIndent(),
            ).param("key", key)
            .param("token", token)
            .param("account", accountId)
            .param("at", now.utc())
            .update() == 1

    /** Marks the profile ready and ends the lease. False when [token] no longer holds the PROFILE_PENDING row. */
    fun ready(
        key: String,
        token: UUID,
        accountId: UUID,
        now: Instant,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning
                SET status = 'READY', last_error_code = NULL, ready_at = :at, updated_at = :at,
                    lease_token = NULL, leased_until = NULL
                WHERE provisioning_key = :key AND lease_token = :token AND status = 'PROFILE_PENDING'
                    AND account_id = :account
                """.trimIndent(),
            ).param("key", key)
            .param("token", token)
            .param("account", accountId)
            .param("at", now.utc())
            .update() == 1

    /**
     * Records a retryable failure of the current step — when it may run again and the consecutive 403 count — and
     * ends the lease. False when [token] no longer holds the row.
     */
    @Suppress("LongParameterList")
    fun retryLater(
        key: String,
        token: UUID,
        code: String,
        nextAttemptAt: Instant,
        forbiddenStreak: Int,
        now: Instant,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning
                SET attempts = attempts + 1, last_error_code = :code, next_attempt_at = :next,
                    forbidden_streak = :streak, updated_at = :at, lease_token = NULL, leased_until = NULL
                WHERE provisioning_key = :key AND lease_token = :token AND status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING')
                """.trimIndent(),
            ).param("key", key)
            .param("token", token)
            .param("code", code)
            .param("next", nextAttemptAt.utc())
            .param("streak", forbiddenStreak)
            .param("at", now.utc())
            .update() == 1

    /**
     * Ends the key with a permanent refusal, recording the step it failed in, and ends the lease. A READY row is
     * never failed. False when [token] no longer holds the row.
     */
    fun fail(
        key: String,
        token: UUID,
        code: String,
        now: Instant,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning
                SET status = 'FAILED', attempts = attempts + 1, last_error_code = :code, updated_at = :at,
                    failed_step = CASE status WHEN 'PROFILE_PENDING' THEN 'PROFILE' ELSE 'ACCOUNT' END,
                    lease_token = NULL, leased_until = NULL
                WHERE provisioning_key = :key AND lease_token = :token AND status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING')
                """.trimIndent(),
            ).param("key", key)
            .param("token", token)
            .param("code", code)
            .param("at", now.utc())
            .update() == 1

    /**
     * Leases the single most overdue row that nobody holds to [token] until [leaseUntil], so other workers and
     * admin requests leave it alone while its remote calls run without a database lock. Rows with [forbiddenLimit]
     * or more consecutive 403 answers are suspended and never leased. Returns null when nothing is due.
     */
    fun leaseNext(
        token: UUID,
        now: Instant,
        leaseUntil: Instant,
        forbiddenLimit: Int,
    ): String? =
        jdbc
            .sql(
                """
                UPDATE ai_user_provisioning SET lease_token = :token, leased_until = :lease
                WHERE provisioning_key = (
                    SELECT provisioning_key FROM ai_user_provisioning
                    WHERE status IN ('ACCOUNT_PENDING', 'PROFILE_PENDING') AND next_attempt_at <= :now
                        AND (leased_until IS NULL OR leased_until <= :now)
                        AND forbidden_streak < :forbiddenLimit
                    ORDER BY next_attempt_at
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING provisioning_key
                """.trimIndent(),
            ).param("token", token)
            .param("now", now.utc())
            .param("lease", leaseUntil.utc())
            .param("forbiddenLimit", forbiddenLimit)
            .query { row, _ -> row.getString("provisioning_key") }
            .optional()
            .orElse(null)

    private fun ResultSet.provisioning() =
        AiUserProvisioning(
            key = getString("provisioning_key"),
            profile = AiProfileSpec(getLong("approved_config_version"), getString("nickname"), getString("bio")),
            status = ProvisioningStatus.valueOf(getString("status")),
            accountId = getObject("account_id", UUID::class.java),
            attempts = getInt("attempts"),
            lastErrorCode = getString("last_error_code"),
            forbiddenStreak = getInt("forbidden_streak"),
            failedStep = getString("failed_step")?.let(ProvisioningStep::valueOf),
            nextAttemptAt = instant("next_attempt_at")!!,
            leasedUntil = instant("leased_until"),
            createdAt = instant("created_at")!!,
            updatedAt = instant("updated_at")!!,
            readyAt = instant("ready_at"),
        )

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

    private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)
}
