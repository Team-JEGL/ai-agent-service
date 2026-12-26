package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.impression.ImpressionService
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

/**
 * AI impressions for the signed-in user they are about (Duet-D05). Every route acts on the caller's own data only
 * (`sub`), and only stage words are returned, never the number behind them.
 */
@RestController
class ImpressionController(
    private val impressions: ImpressionService,
) {
    @GetMapping("/api/v1/ai/impressions")
    fun mine(
        @AuthenticationPrincipal jwt: Jwt,
    ): Map<String, Any?> =
        linkedMapOf(
            "items" to
                impressions.viewsOf(user(jwt)).map {
                    linkedMapOf(
                        "aiUserId" to it.aiUserId.toString(),
                        "stage" to it.stage.name,
                        "stageLabel" to it.stage.label,
                        "updatedAt" to it.updatedAt.toString(),
                    )
                },
        )

    @GetMapping("/api/v1/ai/impressions/consent")
    fun consent(
        @AuthenticationPrincipal jwt: Jwt,
    ): Map<String, Any?> = consentView(impressions.consentedAt(user(jwt)))

    /** The explicit opt-in. */
    @PutMapping("/api/v1/ai/impressions/consent")
    fun agree(
        @AuthenticationPrincipal jwt: Jwt,
    ): Map<String, Any?> = consentView(impressions.agree(user(jwt)))

    /** Opts out and deletes every impression of the caller at once. */
    @DeleteMapping("/api/v1/ai/impressions/consent")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun withdraw(
        @AuthenticationPrincipal jwt: Jwt,
    ) = impressions.withdraw(user(jwt))

    private fun consentView(consentedAt: Instant?): Map<String, Any?> =
        linkedMapOf(
            "featureEnabled" to impressions.enabled,
            "consented" to (consentedAt != null),
            "consentedAt" to consentedAt?.toString(),
        )

    private fun user(jwt: Jwt): UUID = UUID.fromString(jwt.subject)
}
