package com.github.teamjegl.ai.gateway.web

import com.github.teamjegl.ai.gateway.GatewayProperties
import com.github.teamjegl.ai.gateway.audit.AuditEntry
import com.github.teamjegl.ai.gateway.audit.AuditOutcome
import com.github.teamjegl.ai.gateway.audit.InferenceAudit
import com.github.teamjegl.ai.shared.PlatformTokens
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.TokenSettings
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.web.SecurityFilterChain
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@Configuration(proxyBeanMethods = false)
class GatewaySecurity(
    private val properties: GatewayProperties,
) {
    @Bean
    fun jwtDecoder(): JwtDecoder = properties.security.let { PlatformTokens.decoder(TokenSettings(it.issuer, it.jwkSetUri, it.audience)) }

    @Bean
    fun security(
        http: HttpSecurity,
        problems: Problems,
        audit: InferenceAudit,
    ): SecurityFilterChain =
        PlatformTokens
            .configure(http, problems, { request, status, code, caller ->
                if (request.requestURI == INFERENCES) {
                    val outcome = AuditOutcome.AUTH_REJECTED
                    audit.record(AuditEntry(outcome, status, Problems.traceId(request), caller?.clientId, reasonCode = code))
                }
            }) {
                it
                    .requestMatchers(HttpMethod.POST, INFERENCES)
                    .access(PlatformTokens.service(properties.security.scope))
                it.anyRequest().denyAll()
            }.build()

    /** Outbound service tokens are issued by auth-service, which is outside this phase: fail closed. */
    @Bean
    @ConditionalOnMissingBean
    fun serviceTokens(): ServiceTokenProvider = ServiceTokenProvider.UNCONFIGURED

    /** Provider calls run on virtual threads so a deadline can cancel them. */
    @Bean(destroyMethod = "close")
    fun providerExecutor(): ExecutorService = Executors.newVirtualThreadPerTaskExecutor()

    private companion object {
        const val INFERENCES = "/api/v1/internal/ai/inferences"
    }
}
