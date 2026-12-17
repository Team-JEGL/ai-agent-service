package com.github.teamjegl.ai.agent

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("ai.agent")
data class AgentProperties(
    val security: Security,
    val task: Task = Task(),
    val gateway: Gateway = Gateway(),
    val audit: Audit = Audit(),
) {
    /** SAS verification values. Scopes are placeholders until the SAS registration contract. */
    data class Security(
        val issuer: String,
        val jwkSetUri: String = "",
        val audience: String = "ai-agent-service",
        val adminScope: String = "ai.agent:admin",
        val killSwitchApproveScope: String = "ai.kill-switch:approve",
        val killSwitchReleaseScope: String = "ai.kill-switch:release",
        val permitScope: String = "ai.task:read",
        val permitCallers: Set<String> = setOf("ai-gateway"),
    )

    data class Task(
        val ttl: Duration = Duration.ofMinutes(5),
        val permitTtl: Duration = Duration.ofSeconds(2),
    ) {
        init {
            require(permitTtl >= MIN_PERMIT_TTL && permitTtl <= MAX_PERMIT_TTL) {
                "permitTtl must be between 1ms and $MAX_PERMIT_TTL"
            }
        }

        companion object {
            val MIN_PERMIT_TTL: Duration = Duration.ofMillis(1)
            val MAX_PERMIT_TTL: Duration = Duration.ofSeconds(5)
        }
    }

    /** Gateway client. Retry rules follow ai-gateway/README.md (503·504: at most 2 retries). */
    data class Gateway(
        val baseUrl: String = "http://localhost:8080",
        val timeout: Duration = Duration.ofSeconds(15),
        val audience: String = "ai-gateway",
        val maxRetries: Int = 2,
        val keyRetention: Duration = Duration.ofHours(24),
    )

    /** Append-only admin audit retention and dedicated purger datasource (D-V41-28). */
    data class Audit(
        val retention: Duration = Duration.ofDays(90),
        val purge: Purge = Purge(),
    ) {
        data class Purge(
            val url: String = "",
            val username: String = "",
            val password: String = "",
        )
    }
}
