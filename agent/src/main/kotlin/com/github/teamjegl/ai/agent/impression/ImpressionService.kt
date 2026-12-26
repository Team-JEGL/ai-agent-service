package com.github.teamjegl.ai.agent.impression

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.agent.dialogue.PersonaCatalog
import com.github.teamjegl.ai.shared.ProblemException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One impression as its user may see it: the AI and a stage word, no number. */
data class ImpressionView(
    val aiUserId: UUID,
    val stage: ImpressionStage,
    val updatedAt: Instant,
)

/**
 * What each AI thinks of each user who opted in (Duet-D05): a score the server moves once a day, used only to
 * colour the AI's tone and small talk. Help, rules, rewards and verdicts are the same for everyone, so nothing but
 * the prompt's tone line ([toneStage]) and the user's own view ([viewsOf]) may read it.
 *
 * - Nothing is stored without consent, and withdrawing it deletes everything at once.
 * - The feature is off by default until the retention period (Q-14) is decided. While off nothing new is stored,
 *   computed or used, but a user can still see and delete what exists.
 */
@Service
class ImpressionService(
    private val store: ImpressionStore,
    private val personas: PersonaCatalog,
    private val properties: AgentProperties,
    private val clock: Clock,
    private val transactions: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val settings get() = properties.impression

    val enabled: Boolean get() = settings.enabled

    fun consentedAt(userId: UUID): Instant? = store.consentedAt(userId)

    /** Opts the user in. Idempotent: the first consent time stays. */
    @Transactional
    fun agree(userId: UUID): Instant {
        if (!enabled) throw ProblemException(409, "AI_IMPRESSION_DISABLED")
        return store.saveConsent(userId, clock.instant())
    }

    /** Opts the user out and deletes every impression and pending signal immediately. Idempotent. */
    @Transactional
    fun withdraw(userId: UUID) = store.deleteConsent(userId)

    /** The user's own impressions, as stage words. */
    fun viewsOf(userId: UUID): List<ImpressionView> = store.impressions(userId).map { ImpressionView(it.aiUserId, stage(it), it.updatedAt) }

    /** Counts [signal] for the next daily batch. Does nothing while the feature is off or without consent. */
    fun record(
        userId: UUID,
        agentId: UUID,
        signal: ImpressionSignal,
    ) {
        // Checked before the transaction opens: while off, an answer costs no database access here.
        if (!enabled) return
        transactions.executeWithoutResult {
            // The lock keeps a concurrent withdrawal from racing the insert.
            if (store.consentedAt(userId, lock = true) != null) store.addSignal(userId, agentId, today(), signal)
        }
    }

    /** The stage that may colour [agentId]'s tone towards the user, or null when there is none to use. */
    fun toneStage(
        userId: UUID,
        agentId: UUID,
    ): ImpressionStage? = if (enabled) store.impressions(userId).firstOrNull { it.agentId == agentId }?.let(::stage) else null

    /**
     * The daily batch: applies the signals of finished village days and deletes them, one transaction per user.
     * Running it again, late, or on several instances changes nothing more, because a signal is gone once applied.
     */
    @Scheduled(cron = "\${ai.agent.impression.batch-cron:0 10 0 * * *}", zone = "\${ai.agent.info-desk.zone:Asia/Seoul}")
    fun reflectFinishedDays() {
        if (!enabled) return
        val today = today()
        var after: UUID? = null
        do {
            val users = store.usersWithSignals(today, after, settings.batchSize)
            users.forEach { user ->
                try {
                    transactions.executeWithoutResult { reflect(user, today) }
                } catch (e: DataAccessException) {
                    // The signals stay for the next run; the other users go on.
                    log.warn("Impression batch skipped one user: {}", e.javaClass.simpleName)
                }
            }
            after = users.lastOrNull()
        } while (users.size == settings.batchSize)
    }

    private fun reflect(
        userId: UUID,
        today: LocalDate,
    ) {
        if (store.consentedAt(userId, lock = true) == null) return
        val scores = store.impressions(userId).associate { it.agentId to it.score }
        val now = clock.instant()
        store.takeSignals(userId, today).groupBy { it.agentId }.forEach { (agentId, signals) ->
            // Day by day, so a late batch gives the same result as one that ran every day.
            val days = signals.groupBy { it.day }.toSortedMap().values
            val score = days.fold(scores[agentId] ?: 0) { score, day -> (score + change(day)).coerceIn(IMPRESSION_SCORES) }
            store.saveScore(userId, agentId, score, now)
        }
    }

    private fun change(day: List<SignalCount>): Int {
        val limit = settings.maxDailyChange.toLong()
        return day.sumOf { it.occurrences * settings.weightOf(it.signal) }.coerceIn(-limit, limit).toInt()
    }

    private fun stage(impression: Impression): ImpressionStage {
        val keeper =
            properties.infoDesk.keepers.values
                .firstOrNull { it.agentId == impression.agentId }
        val own = keeper?.let { personas.find(it.personaKey) }?.impressionThresholds
        return (own ?: settings.thresholds).stageOf(impression.score)
    }

    private fun today(): LocalDate = clock.instant().atZone(properties.infoDesk.zone).toLocalDate()
}
