package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.shared.PlatformTokens
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.TokenSettings
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.authorization.AuthorizationManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.RequestAuthorizationContext

@Configuration(proxyBeanMethods = false)
class AgentSecurity(
    private val properties: AgentProperties,
) {
    @Bean
    fun jwtDecoder(): JwtDecoder = properties.security.let { PlatformTokens.decoder(TokenSettings(it.issuer, it.jwkSetUri, it.audience)) }

    @Bean
    fun security(
        http: HttpSecurity,
        problems: Problems,
    ): SecurityFilterChain =
        PlatformTokens
            .configure(http, problems) {
                // Admin paths and the Kill Switch need ADMIN, MFA and the admin scope (D-V41-28).
                it.requestMatchers("/api/v1/admin/ai/**").access(PlatformTokens.admin(properties.security.adminScope))
                it
                    .requestMatchers("/api/v1/internal/ai/tasks/*/inference-permit")
                    .access(permitCaller(PlatformTokens.service(properties.security.permitScope)))
                it.anyRequest().denyAll()
            }.build()

    /** Outbound service tokens are issued by auth-service, which is outside this phase: fail closed. */
    @Bean
    @ConditionalOnMissingBean
    fun serviceTokens(): ServiceTokenProvider = ServiceTokenProvider.UNCONFIGURED

    private fun permitCaller(base: AuthorizationManager<RequestAuthorizationContext>): AuthorizationManager<RequestAuthorizationContext> =
        AuthorizationManager { authentication, context ->
            val decision = base.authorize(authentication, context)
            if (decision?.isGranted != true) return@AuthorizationManager decision
            val client = (authentication.get() as? JwtAuthenticationToken)?.token?.getClaimAsString("client_id")
            AuthorizationDecision(client in properties.security.permitCallers)
        }
}
