package com.github.teamjegl.ai.agent.infodesk

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** One item the outgoing keeper hands over. [content] is user-derived data and is only ever used as data. */
data class HandoffItem(
    val type: HandoffItemType,
    val content: String,
)

/**
 * Shift handoff memos (Duet-D75) through the dedicated memory-write path of AMC §2: the server checks the item
 * type, the source (the keeper on duty), the target (the next shift), the user's consent and the validity period
 * before anything is stored.
 *
 * - Only item types the user agreed to are written or delivered.
 * - A memo expires at the end of the shift it is handed to and is then physically deleted.
 * - Deletion paths: withdrawing consent deletes the consent and every memo; narrowing consent deletes the memos of
 *   the removed types; the user can delete all memos at any time; expiry deletes the rest.
 * - The feature is off by default until the retention period (Q-14) is decided. While off, nothing new is stored
 *   or delivered, but reads and deletions keep working so a user can always see and remove what exists.
 */
@Service
class HandoffMemoService(
    private val store: HandoffMemoStore,
    private val villageClock: VillageClock,
    private val properties: AgentProperties,
    private val clock: Clock,
    private val transactions: TransactionTemplate,
) {
    private val ids = UuidV7Generator()
    private val settings get() = properties.infoDesk.handoffMemo

    val enabled: Boolean get() = settings.enabled

    fun consent(userId: UUID): HandoffConsent? = store.consent(userId)

    /** Records the item types the user agrees to hand over. Memos of types no longer agreed to are deleted. */
    @Transactional
    fun agree(
        userId: UUID,
        types: Set<HandoffItemType>,
    ): HandoffConsent {
        if (!enabled) throw disabled()
        require(types.isNotEmpty())
        val now = clock.instant()
        val existing = store.consent(userId, lock = true)
        val removed = existing?.itemTypes.orEmpty() - types
        if (removed.isNotEmpty()) store.deleteMemos(userId, removed)
        val consent = HandoffConsent(userId, types, existing?.consentedAt ?: now, now)
        store.saveConsent(consent)
        return consent
    }

    /** Withdraws consent and deletes every memo of the user immediately. Idempotent. */
    @Transactional
    fun withdraw(userId: UUID) {
        store.consent(userId, lock = true)
        store.deleteMemos(userId)
        store.deleteConsent(userId)
    }

    /** The user's own unexpired memos, for transparency. */
    fun memosOf(userId: UUID): List<HandoffMemo> = store.memos(userId, clock.instant())

    fun deleteMemosOf(userId: UUID): Int = store.deleteMemos(userId)

    /**
     * Stores what the keeper on duty hands to the next shift. [fromAgentId] must be the agent serving the shift
     * running now; every item must be of a type the user agreed to.
     */
    @Transactional
    fun handOver(
        userId: UUID,
        fromAgentId: UUID,
        items: List<HandoffItem>,
    ): List<HandoffMemo> {
        if (!enabled) throw disabled()
        val now = clock.instant()
        val shift = villageClock.shiftAt(now)
        if (properties.infoDesk.keepers[shift.role]?.agentId != fromAgentId) {
            throw ProblemException(409, "AI_HANDOFF_SOURCE_NOT_ON_DUTY")
        }
        validate(items)
        val consent = store.consent(userId, lock = true)
        if (consent == null || items.any { it.type !in consent.itemTypes }) {
            throw ProblemException(409, "AI_HANDOFF_NOT_CONSENTED")
        }
        val next = villageClock.nextShift(now)
        val memos =
            items.map {
                HandoffMemo(ids.next(), userId, it.type, it.content, shift.role, fromAgentId, next.role, now, next.endsAt)
            }
        memos.forEach(store::upsertMemo)
        return memos
    }

    /**
     * Memos for the keeper now on duty. Nothing is delivered while the feature is off, to an agent that is not on
     * duty, or for item types the user no longer agrees to.
     */
    fun deliver(
        userId: UUID,
        agentId: UUID,
        now: Instant,
    ): List<HandoffMemo> {
        val shift = villageClock.shiftAt(now)
        val onDuty = enabled && properties.infoDesk.keepers[shift.role]?.agentId == agentId
        val consent = if (onDuty) store.consent(userId) else null
        return consent?.let { agreed -> store.memos(userId, now, shift.role).filter { it.itemType in agreed.itemTypes } }.orEmpty()
    }

    /** Deletes expired memos. Runs whether or not the feature is on, so switching it off leaves nothing behind. */
    @Scheduled(fixedDelayString = "\${ai.agent.info-desk.handoff-memo.purge-delay-ms:60000}")
    fun purgeExpired(): Int {
        var total = 0
        do {
            val batch = transactions.execute { store.purgeExpired(clock.instant(), settings.purgeBatchSize) }
            total += batch
        } while (batch == settings.purgeBatchSize)
        return total
    }

    private fun validate(items: List<HandoffItem>) {
        val errors = mutableListOf<FieldError>()
        if (items.isEmpty()) errors += FieldError("/items", "REQUIRED")
        if (items.map { it.type }.toSet().size != items.size) errors += FieldError("/items", "DUPLICATE")
        items.forEachIndexed { index, item ->
            val content = item.content
            val length = content.codePointCount(0, content.length)
            val valid = content.isNotBlank() && length <= settings.maxContentLength && content.none(Char::isISOControl)
            if (!valid) errors += FieldError("/items/$index/content", "INVALID_FORMAT")
        }
        if (errors.isNotEmpty()) throw ProblemException(400, Problems.VALIDATION_FAILED, errors)
    }

    private fun disabled() = ProblemException(409, "AI_HANDOFF_MEMO_DISABLED")
}
