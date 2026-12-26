package com.github.teamjegl.ai.agent.impression

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** What the server counts towards an impression. Only counts are kept, never what was said. */
enum class ImpressionSignal {
    /** The AI answered the user. */
    TALKED,

    /** The user was hostile to the AI, as established by the server. */
    UNFRIENDLY,
}

/** The only form in which an impression leaves the service: a word, shown to the user it is about (Duet-D05). */
enum class ImpressionStage(
    val label: String,
) {
    DISTANT("거리 둠"),
    NEUTRAL("보통"),
    FAMILIAR("아는 사이"),
    CLOSE("친한 사이"),
}

/** [score] is internal: it is never sent to a user or a model. */
data class Impression(
    val agentId: UUID,
    val aiUserId: UUID,
    val score: Int,
    val updatedAt: Instant,
)

data class SignalCount(
    val agentId: UUID,
    val day: LocalDate,
    val signal: ImpressionSignal,
    val occurrences: Long,
)

@Repository
class ImpressionStore(
    private val jdbc: JdbcClient,
) {
    fun consentedAt(
        userId: UUID,
        lock: Boolean = false,
    ): Instant? =
        jdbc
            .sql("SELECT consented_at FROM ai_impression_consent WHERE user_id = :user" + if (lock) " FOR UPDATE" else "")
            .param("user", userId)
            .query { row, _ -> row.getTimestamp("consented_at").toInstant() }
            .optional()
            .orElse(null)

    /**
     * Returns the consent time, which stays the first one when the user already agreed. The no-op update locks the
     * existing row, so a concurrent withdrawal cannot delete it before this transaction commits.
     */
    fun saveConsent(
        userId: UUID,
        at: Instant,
    ): Instant =
        jdbc
            .sql(
                """
                INSERT INTO ai_impression_consent (user_id, consented_at) VALUES (:user, :at)
                ON CONFLICT (user_id) DO UPDATE SET consented_at = ai_impression_consent.consented_at
                RETURNING consented_at
                """.trimIndent(),
            ).param("user", userId)
            .param("at", at.atOffset(ZoneOffset.UTC))
            .query { row, _ -> row.getTimestamp("consented_at").toInstant() }
            .single()

    /** Deletes the consent and, through the foreign keys, every impression and pending signal of the user. */
    fun deleteConsent(userId: UUID) {
        jdbc.sql("DELETE FROM ai_impression_consent WHERE user_id = :user").param("user", userId).update()
    }

    fun addSignal(
        userId: UUID,
        agentId: UUID,
        day: LocalDate,
        signal: ImpressionSignal,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO ai_impression_signal (user_id, agent_id, signal_on, signal, occurrences)
                VALUES (:user, :agent, :day, :signal, 1)
                ON CONFLICT (user_id, agent_id, signal_on, signal)
                DO UPDATE SET occurrences = ai_impression_signal.occurrences + 1
                """.trimIndent(),
            ).param("user", userId)
            .param("agent", agentId)
            .param("day", day)
            .param("signal", signal.name)
            .update()
    }

    /** Users after [after] with signals from days before [before], in ID order. */
    fun usersWithSignals(
        before: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID> =
        jdbc
            .sql(
                """
                SELECT DISTINCT user_id FROM ai_impression_signal
                WHERE signal_on < :before AND (CAST(:after AS UUID) IS NULL OR user_id > CAST(:after AS UUID))
                ORDER BY user_id LIMIT :limit
                """.trimIndent(),
            ).param("before", before)
            .param("after", after?.toString())
            .param("limit", limit)
            .query { row, _ -> row.getObject("user_id", UUID::class.java) }
            .list()

    /** Removes and returns the user's signals from days before [before]. */
    fun takeSignals(
        userId: UUID,
        before: LocalDate,
    ): List<SignalCount> =
        jdbc
            .sql(
                """
                DELETE FROM ai_impression_signal WHERE user_id = :user AND signal_on < :before
                RETURNING agent_id, signal_on, signal, occurrences
                """.trimIndent(),
            ).param("user", userId)
            .param("before", before)
            .query { row, _ ->
                SignalCount(
                    row.getObject("agent_id", UUID::class.java),
                    row.getObject("signal_on", LocalDate::class.java),
                    ImpressionSignal.valueOf(row.getString("signal")),
                    row.getLong("occurrences"),
                )
            }.list()

    fun impressions(userId: UUID): List<Impression> =
        jdbc
            .sql(
                """
                SELECT i.agent_id, a.user_id AS ai_user_id, i.score, i.updated_at
                FROM ai_impression i JOIN ai_agent a ON a.id = i.agent_id
                WHERE i.user_id = :user ORDER BY i.agent_id
                """.trimIndent(),
            ).param("user", userId)
            .query { row, _ ->
                Impression(
                    row.getObject("agent_id", UUID::class.java),
                    row.getObject("ai_user_id", UUID::class.java),
                    row.getInt("score"),
                    row.getTimestamp("updated_at").toInstant(),
                )
            }.list()

    fun saveScore(
        userId: UUID,
        agentId: UUID,
        score: Int,
        at: Instant,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO ai_impression (user_id, agent_id, score, updated_at) VALUES (:user, :agent, :score, :at)
                ON CONFLICT (user_id, agent_id) DO UPDATE SET score = EXCLUDED.score, updated_at = EXCLUDED.updated_at
                """.trimIndent(),
            ).param("user", userId)
            .param("agent", agentId)
            .param("score", score)
            .param("at", at.atOffset(ZoneOffset.UTC))
            .update()
    }
}
