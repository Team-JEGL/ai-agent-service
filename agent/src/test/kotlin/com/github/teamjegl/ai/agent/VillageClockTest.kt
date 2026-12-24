package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.infodesk.InfoDeskProperties
import com.github.teamjegl.ai.agent.infodesk.KeeperRole
import com.github.teamjegl.ai.agent.infodesk.VillageClock
import com.github.teamjegl.ai.agent.infodesk.VillagePhase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

class VillageClockTest {
    private fun clock(desk: InfoDeskProperties = InfoDeskProperties()) =
        VillageClock(AgentProperties(security = AgentProperties.Security(issuer = "https://issuer.invalid"), infoDesk = desk))

    /** KST wall time on 2026-12-24 as a UTC instant. */
    private fun kst(time: String) = Instant.parse("2026-12-24T$time:00+09:00")

    @Test
    fun `four KST phases with half-open boundaries`() {
        val clock = clock()
        assertThat(clock.phaseAt(kst("05:59")).phase).isEqualTo(VillagePhase.NIGHT)
        assertThat(clock.phaseAt(kst("06:00")).phase).isEqualTo(VillagePhase.DAWN)
        assertThat(clock.phaseAt(kst("06:59")).phase).isEqualTo(VillagePhase.DAWN)
        assertThat(clock.phaseAt(kst("07:00")).phase).isEqualTo(VillagePhase.DAY)
        assertThat(clock.phaseAt(kst("17:59")).phase).isEqualTo(VillagePhase.DAY)
        assertThat(clock.phaseAt(kst("18:00")).phase).isEqualTo(VillagePhase.DUSK)
        assertThat(clock.phaseAt(kst("19:00")).phase).isEqualTo(VillagePhase.NIGHT)
        assertThat(clock.phaseAt(kst("23:59")).phase).isEqualTo(VillagePhase.NIGHT)

        // Results are UTC instants; the night that covers 02:00 KST began at 19:00 KST the day before.
        val night = clock.phaseAt(kst("02:00"))
        assertThat(night.startsAt).isEqualTo(Instant.parse("2026-12-23T10:00:00Z"))
        assertThat(night.endsAt).isEqualTo(Instant.parse("2026-12-23T21:00:00Z"))
        val day = clock.phaseAt(kst("12:00"))
        assertThat(day.startsAt).isEqualTo(Instant.parse("2026-12-23T22:00:00Z"))
        assertThat(day.endsAt).isEqualTo(Instant.parse("2026-12-24T09:00:00Z"))
    }

    @Test
    fun `day keeper by day and night keeper by night, changing at day and night start`() {
        val clock = clock()
        val day = clock.shiftAt(kst("18:30"))
        assertThat(day.role).isEqualTo(KeeperRole.DAY_KEEPER)
        assertThat(day.phase.phase).isEqualTo(VillagePhase.DUSK)
        assertThat(day.startsAt).isEqualTo(kst("07:00"))
        assertThat(day.endsAt).isEqualTo(kst("19:00"))

        val night = clock.shiftAt(kst("06:30"))
        assertThat(night.role).isEqualTo(KeeperRole.NIGHT_KEEPER)
        assertThat(night.startsAt).isEqualTo(Instant.parse("2026-12-23T10:00:00Z"))
        assertThat(night.endsAt).isEqualTo(kst("07:00"))

        val next = clock.nextShift(kst("12:00"))
        assertThat(next.role).isEqualTo(KeeperRole.NIGHT_KEEPER)
        assertThat(next.startsAt).isEqualTo(kst("19:00"))
        assertThat(next.endsAt).isEqualTo(Instant.parse("2026-12-24T22:00:00Z"))
    }

    @Test
    fun `boundaries, keepers and zone come from settings`() {
        val desk =
            InfoDeskProperties(
                zone = ZoneId.of("UTC"),
                phaseStarts =
                    mapOf(
                        VillagePhase.DAWN to LocalTime.of(5, 30),
                        VillagePhase.DAY to LocalTime.of(8, 0),
                        VillagePhase.DUSK to LocalTime.of(17, 0),
                        VillagePhase.NIGHT to LocalTime.of(20, 0),
                    ),
                phaseKeepers =
                    mapOf(
                        VillagePhase.DAWN to KeeperRole.DAY_KEEPER,
                        VillagePhase.DAY to KeeperRole.DAY_KEEPER,
                        VillagePhase.DUSK to KeeperRole.NIGHT_KEEPER,
                        VillagePhase.NIGHT to KeeperRole.NIGHT_KEEPER,
                    ),
            )
        val clock = clock(desk)
        assertThat(clock.phaseAt(Instant.parse("2026-12-24T05:30:00Z")).phase).isEqualTo(VillagePhase.DAWN)
        val shift = clock.shiftAt(Instant.parse("2026-12-24T17:00:00Z"))
        assertThat(shift.role).isEqualTo(KeeperRole.NIGHT_KEEPER)
        assertThat(shift.startsAt).isEqualTo(Instant.parse("2026-12-24T17:00:00Z"))
        assertThat(shift.endsAt).isEqualTo(Instant.parse("2026-12-25T05:30:00Z"))
    }

    @Test
    fun `invalid clock settings fail at startup`() {
        val starts = InfoDeskProperties.DEFAULT_PHASE_STARTS
        assertThatThrownBy { InfoDeskProperties(phaseStarts = starts - VillagePhase.DUSK) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { InfoDeskProperties(phaseStarts = starts + (VillagePhase.DUSK to LocalTime.of(7, 0))) }
            .isInstanceOf(IllegalArgumentException::class.java)
        // Out of order: night before day.
        assertThatThrownBy { InfoDeskProperties(phaseStarts = starts + (VillagePhase.NIGHT to LocalTime.of(6, 30))) }
            .isInstanceOf(IllegalArgumentException::class.java)
        val oneKeeper = VillagePhase.entries.associateWith { KeeperRole.DAY_KEEPER }
        assertThatThrownBy { InfoDeskProperties(phaseKeepers = oneKeeper) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { InfoDeskProperties.HandoffMemo(maxContentLength = 1001) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
