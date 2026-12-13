package com.github.teamjegl.ai.shared

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A settable UTC clock for tests. */
class TestClock(
    @Volatile var now: Instant = Instant.parse("2026-12-14T00:00:10Z"),
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(duration: Duration) {
        now += duration
    }
}
