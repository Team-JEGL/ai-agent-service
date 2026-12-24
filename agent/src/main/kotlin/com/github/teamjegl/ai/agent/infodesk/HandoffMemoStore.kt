package com.github.teamjegl.ai.agent.infodesk

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Item types a user can agree to have handed over between keepers. Only these exist; a memo never carries a
 * free-form category, and each item is stored as data, never as instructions.
 */
enum class HandoffItemType {
    /** How the user wants to be addressed. */
    PREFERRED_NAME,

    /** A request the user asked the desk to keep helping with. */
    OPEN_REQUEST,

    /** Where the user is in a guide the desk was walking them through. */
    GUIDE_PROGRESS,
}

data class HandoffConsent(
    val userId: UUID,
    val itemTypes: Set<HandoffItemType>,
    val consentedAt: Instant,
    val updatedAt: Instant,
)

data class HandoffMemo(
    val id: UUID,
    val userId: UUID,
    val itemType: HandoffItemType,
    val content: String,
    val fromRole: KeeperRole,
    val fromAgentId: UUID,
    val toRole: KeeperRole,
    val createdAt: Instant,
    val expiresAt: Instant,
)

@Repository
class HandoffMemoStore(
    private val jdbc: JdbcClient,
) {
    fun consent(
        userId: UUID,
        lock: Boolean = false,
    ): HandoffConsent? =
        jdbc
            .sql(
                "SELECT user_id, item_types, consented_at, updated_at FROM ai_info_desk_handoff_consent WHERE user_id = :user" +
                    if (lock) " FOR UPDATE" else "",
            ).param("user", userId)
            .query { row, _ -> row.consent() }
            .optional()
            .orElse(null)

    fun saveConsent(consent: HandoffConsent) {
        jdbc
            .sql(
                """
                INSERT INTO ai_info_desk_handoff_consent (user_id, item_types, consented_at, updated_at)
                VALUES (:user, :types, :consentedAt, :updatedAt)
                ON CONFLICT (user_id) DO UPDATE SET item_types = EXCLUDED.item_types, updated_at = EXCLUDED.updated_at
                """.trimIndent(),
            ).param("user", consent.userId)
            .param(
                "types",
                consent.itemTypes
                    .map { it.name }
                    .sorted()
                    .toTypedArray(),
            ).param("consentedAt", consent.consentedAt.utc())
            .param("updatedAt", consent.updatedAt.utc())
            .update()
    }

    fun deleteConsent(userId: UUID): Boolean =
        jdbc.sql("DELETE FROM ai_info_desk_handoff_consent WHERE user_id = :user").param("user", userId).update() > 0

    /** One memo per user and item type: a newer handover replaces the older one. */
    fun upsertMemo(memo: HandoffMemo) {
        jdbc
            .sql(
                """
                INSERT INTO ai_info_desk_handoff_memo (id, user_id, item_type, content, from_role, from_agent_id,
                    to_role, created_at, expires_at)
                VALUES (:id, :user, :type, :content, :fromRole, :fromAgent, :toRole, :createdAt, :expiresAt)
                ON CONFLICT (user_id, item_type) DO UPDATE SET id = EXCLUDED.id, content = EXCLUDED.content,
                    from_role = EXCLUDED.from_role, from_agent_id = EXCLUDED.from_agent_id, to_role = EXCLUDED.to_role,
                    created_at = EXCLUDED.created_at, expires_at = EXCLUDED.expires_at
                """.trimIndent(),
            ).param("id", memo.id)
            .param("user", memo.userId)
            .param("type", memo.itemType.name)
            .param("content", memo.content)
            .param("fromRole", memo.fromRole.name)
            .param("fromAgent", memo.fromAgentId)
            .param("toRole", memo.toRole.name)
            .param("createdAt", memo.createdAt.utc())
            .param("expiresAt", memo.expiresAt.utc())
            .update()
    }

    /** Unexpired memos of [userId], optionally only those handed to [toRole]. */
    fun memos(
        userId: UUID,
        now: Instant,
        toRole: KeeperRole? = null,
    ): List<HandoffMemo> =
        jdbc
            .sql(
                """
                SELECT id, user_id, item_type, content, from_role, from_agent_id, to_role, created_at, expires_at
                FROM ai_info_desk_handoff_memo
                WHERE user_id = :user AND expires_at > :now AND (CAST(:role AS TEXT) IS NULL OR to_role = :role)
                ORDER BY item_type
                """.trimIndent(),
            ).param("user", userId)
            .param("now", now.utc())
            .param("role", toRole?.name)
            .query { row, _ -> row.memo() }
            .list()

    fun deleteMemos(
        userId: UUID,
        types: Collection<HandoffItemType>? = null,
    ): Int =
        jdbc
            .sql(
                "DELETE FROM ai_info_desk_handoff_memo WHERE user_id = :user" +
                    if (types == null) "" else " AND item_type = ANY(:types)",
            ).param("user", userId)
            .apply { if (types != null) param("types", types.map { it.name }.toTypedArray()) }
            .update()

    /** Physically deletes up to [limit] expired memos. */
    fun purgeExpired(
        now: Instant,
        limit: Int,
    ): Int =
        jdbc
            .sql(
                """
                DELETE FROM ai_info_desk_handoff_memo WHERE id IN (
                    SELECT id FROM ai_info_desk_handoff_memo WHERE expires_at <= :now LIMIT :limit FOR UPDATE SKIP LOCKED
                )
                """.trimIndent(),
            ).param("now", now.utc())
            .param("limit", limit)
            .update()

    private fun ResultSet.consent(): HandoffConsent {
        @Suppress("UNCHECKED_CAST")
        val types = (getArray("item_types").array as Array<String>).map(HandoffItemType::valueOf).toSet()
        return HandoffConsent(
            getObject("user_id", UUID::class.java),
            types,
            getTimestamp("consented_at").toInstant(),
            getTimestamp("updated_at").toInstant(),
        )
    }

    private fun ResultSet.memo() =
        HandoffMemo(
            id = getObject("id", UUID::class.java),
            userId = getObject("user_id", UUID::class.java),
            itemType = HandoffItemType.valueOf(getString("item_type")),
            content = getString("content"),
            fromRole = KeeperRole.valueOf(getString("from_role")),
            fromAgentId = getObject("from_agent_id", UUID::class.java),
            toRole = KeeperRole.valueOf(getString("to_role")),
            createdAt = getTimestamp("created_at").toInstant(),
            expiresAt = getTimestamp("expires_at").toInstant(),
        )

    private fun Instant.utc() = atOffset(ZoneOffset.UTC)
}
