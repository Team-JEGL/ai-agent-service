package com.github.teamjegl.ai.agent.infodesk

import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

/** The four phases of the single village clock (Duet-D75), in their order through one day. */
enum class VillagePhase { DAWN, DAY, DUSK, NIGHT }

/** Info desk keepers: one for the day shift, one for the night shift (Duet-D75). */
enum class KeeperRole { DAY_KEEPER, NIGHT_KEEPER }

/**
 * Info desk settings (`ai.agent.info-desk`). Every value here is a lab hypothesis to be tuned after launch, so
 * none of it is hard-coded outside these defaults.
 *
 * - [zone] and [phaseStarts]: the one village clock. A phase runs from its start up to the next phase's start;
 *   the defaults are 06:00 dawn, 07:00 day, 18:00 dusk, 19:00 night in KST. Instants are still stored and
 *   compared in UTC; the zone only places the boundaries.
 * - [phaseKeepers]: which keeper covers each phase. By default the outgoing keeper stays through the twilight
 *   phase, so the shifts change at the start of day and of night.
 * - [keepers]: the agent and persona serving each role. Injected per environment; nothing is configured here
 *   because the AI user settings are private operating data. [personasPath] points at the private persona file.
 * - [modelId]: Mock only (D-V41-21). Paid models need a separate approval.
 */
data class InfoDeskProperties(
    val zone: ZoneId = ZoneId.of("Asia/Seoul"),
    val phaseStarts: Map<VillagePhase, LocalTime> = DEFAULT_PHASE_STARTS,
    val phaseKeepers: Map<VillagePhase, KeeperRole> = DEFAULT_PHASE_KEEPERS,
    val keepers: Map<KeeperRole, Keeper> = emptyMap(),
    val personasPath: String = "",
    val modelId: String = "mock:fixture-v1",
    val maxMessageLength: Int = DEFAULT_MAX_MESSAGE_LENGTH,
    val handoffMemo: HandoffMemo = HandoffMemo(),
) {
    init {
        require(phaseStarts.keys == VillagePhase.entries.toSet()) { "every village phase needs a start time" }
        require(phaseStarts.values.toSet().size == VillagePhase.entries.size) { "village phase starts must differ" }
        val byTime = phaseStarts.entries.sortedBy { it.value }.map { it.key }
        val rotated = byTime.indexOf(VillagePhase.DAWN).let { byTime.drop(it) + byTime.take(it) }
        require(rotated == VillagePhase.entries) { "village phases must follow dawn, day, dusk, night" }
        require(phaseKeepers.keys == VillagePhase.entries.toSet()) { "every village phase needs a keeper role" }
        require(phaseKeepers.values.toSet() == KeeperRole.entries.toSet()) { "both keepers must take a shift" }
        require(maxMessageLength > 0)
    }

    fun accepts(message: String): Boolean =
        message.isNotBlank() && message.codePointCount(0, message.length) <= minOf(maxMessageLength, DEFAULT_MAX_MESSAGE_LENGTH)

    /** The agent serving a keeper role and the key of its persona in the private persona file. */
    data class Keeper(
        val agentId: UUID,
        val personaKey: String,
    )

    /**
     * Shift handoff memo (Duet-D75, AMC §2). Off by default: the retention period for AI memory about a user is
     * not decided yet (Q-14), so nothing is stored until it is. When switched on, a memo only lives until the end
     * of the shift it is handed to — the shortest period in which it can still be delivered — and expired rows
     * are deleted, not just hidden.
     */
    data class HandoffMemo(
        val enabled: Boolean = false,
        val maxContentLength: Int = DEFAULT_MAX_CONTENT_LENGTH,
        val purgeBatchSize: Int = DEFAULT_PURGE_BATCH,
    ) {
        init {
            require(maxContentLength in 1..MAX_STORED_CONTENT_LENGTH && purgeBatchSize > 0)
        }
    }

    companion object {
        const val DEFAULT_MAX_CONTENT_LENGTH = 200

        /** The column check in V4__info_desk_handoff.sql. */
        const val MAX_STORED_CONTENT_LENGTH = 1000
        const val DEFAULT_MAX_MESSAGE_LENGTH = 8000
        const val DEFAULT_PURGE_BATCH = 500

        val DEFAULT_PHASE_STARTS: Map<VillagePhase, LocalTime> =
            mapOf(
                VillagePhase.DAWN to LocalTime.of(6, 0),
                VillagePhase.DAY to LocalTime.of(7, 0),
                VillagePhase.DUSK to LocalTime.of(18, 0),
                VillagePhase.NIGHT to LocalTime.of(19, 0),
            )

        val DEFAULT_PHASE_KEEPERS: Map<VillagePhase, KeeperRole> =
            mapOf(
                VillagePhase.DAWN to KeeperRole.NIGHT_KEEPER,
                VillagePhase.DAY to KeeperRole.DAY_KEEPER,
                VillagePhase.DUSK to KeeperRole.DAY_KEEPER,
                VillagePhase.NIGHT to KeeperRole.NIGHT_KEEPER,
            )
    }
}
