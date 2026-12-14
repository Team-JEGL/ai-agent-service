package com.github.teamjegl.ai.gateway

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("ai.gateway")
data class GatewayProperties(
    val security: Security,
    val inference: Inference = Inference(),
    val limits: Limits = Limits(),
    val idempotency: Idempotency = Idempotency(),
    val audit: Audit = Audit(),
    val agent: Agent = Agent(),
) {
    /** SAS verification values. Audience and scope are placeholders until the SAS registration contract. */
    data class Security(
        val issuer: String,
        val jwkSetUri: String = "",
        val audience: String = "ai-gateway",
        val scope: String = "ai.inference:invoke",
        val callers: Set<String> = setOf("ai-agent-service"),
    )

    /** Server-side inference deadline and short permit TTL ceiling. */
    data class Inference(
        val timeout: Duration = Duration.ofSeconds(10),
        val maxOutputTokens: Int = 256,
        val maxPermitTtl: Duration = MAX_PERMIT_TTL_LIMIT,
    ) {
        init {
            require(maxPermitTtl > Duration.ZERO && maxPermitTtl <= MAX_PERMIT_TTL_LIMIT) {
                "ai.gateway.inference.max-permit-ttl must be in (0, 5s]"
            }
        }

        companion object {
            val MAX_PERMIT_TTL_LIMIT: Duration = Duration.ofSeconds(5)
        }
    }

    /** D-V41-28: one concurrent inference per agent; per-minute call limits are settings. */
    data class Limits(
        val concurrencyPerAgent: Int = 1,
        val perAgentPerMinute: Int = 6,
        val perCallerPerMinute: Int = 60,
        val perFeaturePerMinute: Int = 60,
    )

    /** D-C09 key retention, 24 hours. */
    data class Idempotency(
        val retention: Duration = Duration.ofHours(24),
    )

    /** D-V41-28 audit retention, 90 days. */
    data class Audit(
        val retention: Duration = Duration.ofDays(90),
        val purge: Purge = Purge(),
    ) {
        /** Dedicated credentials allowed to assume the `ai_gateway_audit_purger` DB role. */
        data class Purge(
            val url: String = "",
            val username: String = "",
            val password: String = "",
        )
    }

    /** Agent task-context API used to check execution permission. */
    data class Agent(
        val baseUrl: String = "http://localhost:8081",
        val timeout: Duration = Duration.ofSeconds(2),
    )
}
