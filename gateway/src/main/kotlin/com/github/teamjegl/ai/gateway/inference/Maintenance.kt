package com.github.teamjegl.ai.gateway.inference

import com.github.teamjegl.ai.gateway.quota.QuotaGuard
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration

/** Removes expired idempotency keys (D-C09) and old rate windows. */
@Component
class Maintenance(
    private val keys: IdempotencyStore,
    private val quota: QuotaGuard,
    private val clock: Clock,
) {
    @Scheduled(fixedDelayString = "\${ai.gateway.maintenance-delay-ms:600000}")
    fun purge() {
        val now = clock.instant()
        keys.purgeExpired(now)
        quota.purgeWindows(now - Duration.ofMinutes(2))
    }
}
