package com.github.teamjegl.ai.agent.infodesk

import com.github.teamjegl.ai.agent.AgentProperties
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.LocalDate

/** One phase occurrence on the village clock: half-open `[startsAt, endsAt)` in UTC. */
data class PhaseSlot(
    val phase: VillagePhase,
    val startsAt: Instant,
    val endsAt: Instant,
)

/** One keeper's shift: the run of consecutive phases covered by the same role, half-open in UTC. */
data class Shift(
    val role: KeeperRole,
    val phase: PhaseSlot,
    val startsAt: Instant,
    val endsAt: Instant,
)

/**
 * The single village clock (Duet-D75) and the info desk roster on top of it. Phase boundaries are local times in
 * the configured zone (KST by default) and every result is a UTC instant, so storage and comparisons stay in UTC.
 */
@Component
class VillageClock(
    properties: AgentProperties,
) {
    private val settings = properties.infoDesk
    private val order =
        settings.phaseStarts.entries
            .sortedBy { it.value }
            .map { it.key }

    fun phaseAt(at: Instant): PhaseSlot {
        val local = at.atZone(settings.zone)
        val today = local.toLocalDate()
        val time = local.toLocalTime()
        // Before the earliest boundary of the day we are still in the last phase that began yesterday.
        val index = order.indexOfLast { settings.phaseStarts.getValue(it) <= time }
        return if (index >= 0) slot(index, today) else slot(order.lastIndex, today.minusDays(1))
    }

    /** The shift running at [at], from the first to the last consecutive phase with the same keeper role. */
    fun shiftAt(at: Instant): Shift {
        val current = phaseAt(at)
        val role = roleOf(current.phase)
        var first = current
        while (roleOf(previous(first).phase) == role) first = previous(first)
        var last = current
        while (roleOf(next(last).phase) == role) last = next(last)
        return Shift(role, current, first.startsAt, last.endsAt)
    }

    /** The shift that takes over when the one running at [at] ends. */
    fun nextShift(at: Instant): Shift = shiftAt(shiftAt(at).endsAt)

    fun roleOf(phase: VillagePhase): KeeperRole = settings.phaseKeepers.getValue(phase)

    private fun next(slot: PhaseSlot): PhaseSlot = phaseAt(slot.endsAt)

    private fun previous(slot: PhaseSlot): PhaseSlot = phaseAt(slot.startsAt.minusNanos(1))

    private fun slot(
        index: Int,
        date: LocalDate,
    ): PhaseSlot {
        val phase = order[index]
        val start = date.atTime(settings.phaseStarts.getValue(phase)).atZone(settings.zone).toInstant()
        val end =
            if (index < order.lastIndex) {
                date.atTime(settings.phaseStarts.getValue(order[index + 1])).atZone(settings.zone).toInstant()
            } else {
                date
                    .plusDays(1)
                    .atTime(settings.phaseStarts.getValue(order[0]))
                    .atZone(settings.zone)
                    .toInstant()
            }
        return PhaseSlot(phase, start, end)
    }
}
