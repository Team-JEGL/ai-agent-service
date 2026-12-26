package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.shared.ClientCredentialsTokenProvider
import com.github.teamjegl.ai.shared.PlatformTokens
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.TokenKind
import com.github.teamjegl.ai.shared.TokenSettings
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.authorization.AuthorizationManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.RequestAuthorizationContext
import java.time.Clock

@Configuration(proxyBeanMethods = false)
class AgentSecurity(
    private val properties: AgentProperties,
) {
    @Bean
    fun jwtDecoder(): JwtDecoder = properties.security.let { PlatformTokens.decoder(TokenSettings(it.issuer, it.jwkSetUri, it.audience)) }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    fun security(
        http: HttpSecurity,
        problems: Problems,
    ): SecurityFilterChain =
        PlatformTokens
            .configure(http, problems) {
                // Separate scopes for Kill Switch approval and release (AMC §2, D-V41-28).
                it
                    .requestMatchers(HttpMethod.POST, "/api/v1/admin/ai/kill-switch/release-requests/*/approve")
                    .access(PlatformTokens.admin(properties.security.killSwitchApproveScope))
                it
                    .requestMatchers(
                        HttpMethod.PUT,
                        "/api/v1/admin/ai/kill-switch",
                        "/api/v1/admin/ai/agents/*/kill-switch",
                    ).access(adminAnyScope(properties.security.adminScope, properties.security.killSwitchReleaseScope))
                it.requestMatchers("/api/v1/admin/ai/**").access(PlatformTokens.admin(properties.security.adminScope))
                it
                    .requestMatchers("/api/v1/internal/ai/tasks/*/inference-permit")
                    .access(permitCaller(PlatformTokens.service(properties.security.permitScope)))
                // Info desk for signed-in users (Duet-D75): reads and handoff consent/memo changes have separate scopes.
                it
                    .requestMatchers(HttpMethod.GET, "/api/v1/ai/info-desk/**")
                    .access(PlatformTokens.user(properties.security.infoDeskReadScope))
                it
                    .requestMatchers(HttpMethod.PUT, "/api/v1/ai/info-desk/handoff-consent")
                    .access(PlatformTokens.user(properties.security.infoDeskHandoffWriteScope))
                it
                    .requestMatchers(
                        HttpMethod.DELETE,
                        "/api/v1/ai/info-desk/handoff-consent",
                        "/api/v1/ai/info-desk/handoff-memos",
                    ).access(PlatformTokens.user(properties.security.infoDeskHandoffWriteScope))
                // AI impressions of the signed-in user (Duet-D05): own view, opt-in and withdrawal only.
                it
                    .requestMatchers(HttpMethod.GET, "/api/v1/ai/impressions", "/api/v1/ai/impressions/consent")
                    .access(PlatformTokens.user(properties.security.impressionReadScope))
                it
                    .requestMatchers(HttpMethod.PUT, "/api/v1/ai/impressions/consent")
                    .access(PlatformTokens.user(properties.security.impressionWriteScope))
                it
                    .requestMatchers(HttpMethod.DELETE, "/api/v1/ai/impressions/consent")
                    .access(PlatformTokens.user(properties.security.impressionWriteScope))
                it.anyRequest().denyAll()
            }.build()

    /** SAS client_credentials tokens; without a configured client key every outbound call fails closed. */
    @Bean
    @ConditionalOnMissingBean
    fun serviceTokens(clock: Clock): ServiceTokenProvider =
        ClientCredentialsTokenProvider.from(properties.serviceClient, properties.security.issuer, clock)

    private fun adminAnyScope(vararg scopes: String): AuthorizationManager<RequestAuthorizationContext> =
        AuthorizationManager { authentication, context ->
            val token = authentication.get() as? JwtAuthenticationToken
            val authorities =
                token
                    ?.authorities
                    ?.map { it.authority }
                    .orEmpty()
                    .toSet()
            val hasScope = scopes.any { "SCOPE_$it" in authorities }
            val reason =
                when {
                    token == null -> "AUTH_UNAUTHENTICATED"
                    !hasScope -> "AUTH_INSUFFICIENT_SCOPE"
                    else -> adminDenial(token.token)
                }
            if (reason == "AUTH_INSUFFICIENT_SCOPE") {
                context.request.setAttribute(REQUIRED_SCOPE, scopes.joinToString(" "))
            }
            if (reason != null) context.request.setAttribute(DENIAL, reason)
            AuthorizationDecision(reason == null)
        }

    private fun adminDenial(jwt: Jwt): String? {
        val roles = jwt.getClaimAsStringList("roles").orEmpty()
        return when {
            PlatformTokens.kind(jwt) != TokenKind.USER || "ADMIN" !in roles -> "AUTH_FORBIDDEN"
            "mfa" !in jwt.getClaimAsStringList("amr").orEmpty() -> "AUTH_MFA_REQUIRED"
            else -> null
        }
    }

    private fun permitCaller(base: AuthorizationManager<RequestAuthorizationContext>): AuthorizationManager<RequestAuthorizationContext> =
        AuthorizationManager { authentication, context ->
            val decision = base.authorize(authentication, context)
            if (decision?.isGranted != true) return@AuthorizationManager decision
            val client = (authentication.get() as? JwtAuthenticationToken)?.token?.getClaimAsString("client_id")
            AuthorizationDecision(client in properties.security.permitCallers)
        }

    private companion object {
        const val REQUIRED_SCOPE = "ai.requiredScope"
        const val DENIAL = "ai.denialCode"
    }
}
