package com.github.teamjegl.ai.shared

import com.nimbusds.jwt.SignedJWT
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.authorization.AuthorizationManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtIssuerValidator
import org.springframework.security.oauth2.jwt.JwtTypeValidator
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.access.intercept.RequestAuthorizationContext
import java.time.Instant

/**
 * Verification settings for SAS-issued access tokens (D-V41-27). Token issuance stays in auth-service;
 * this service only verifies signature, issuer, lifetime, audience, token kind and scope.
 */
data class TokenSettings(
    val issuer: String,
    val jwkSetUri: String = "",
    val audience: String,
)

/** The kind of platform access token (AUTH_INTERFACE: `sub == client_id` without roles/sid is a service token). */
enum class TokenKind { USER, SERVICE }

/** The verified caller. [clientId] is the OAuth client; [subject] is the user for user tokens. */
data class Caller(
    val kind: TokenKind,
    val clientId: String,
    val subject: String,
)

/** Builds the token verification port and the request authorization rules shared by both services. */
@Suppress("TooManyFunctions") // One rule factory per token kind (service, user, admin) keeps the rules in one place.
object PlatformTokens {
    private const val REQUIRED_SCOPE = "ai.requiredScope"
    private const val DENIAL = "ai.denialCode"
    private const val MAX_LIFETIME_SECONDS = 900L
    private const val CLOCK_SKEW_SECONDS = 60L
    private const val MAX_CLAIM = 255

    /** The JWT verification port. Real deployments point it at the SAS issuer; tests use a local test issuer. */
    fun decoder(settings: TokenSettings): JwtDecoder {
        val builder =
            if (settings.jwkSetUri.isBlank()) {
                NimbusJwtDecoder.withIssuerLocation(settings.issuer)
            } else {
                NimbusJwtDecoder.withJwkSetUri(settings.jwkSetUri)
            }
        val decoder = builder.jwsAlgorithm(SignatureAlgorithm.RS256).build()
        val tokenType = JwtTypeValidator("at+jwt", "application/at+jwt", "JWT").apply { setAllowEmpty(true) }
        val standard = JwtValidators.createDefaultWithValidators(JwtIssuerValidator(settings.issuer), tokenType)
        decoder.setJwtValidator { jwt ->
            val result = standard.validate(jwt)
            if (result.hasErrors()) result else validateClaims(jwt, settings.audience)
        }
        return decoder
    }

    fun kind(jwt: Jwt): TokenKind? {
        val client = jwt.getClaimAsString("client_id")
        val service = jwt.subject == client && !jwt.hasClaim("roles") && !jwt.hasClaim("sid")
        val user =
            jwt.subject != client && isUuid7(jwt.subject) &&
                listOf("roles", "sid", "auth_time", "amr").all(jwt::hasClaim)
        return when {
            service -> TokenKind.SERVICE
            user -> TokenKind.USER
            else -> null
        }
    }

    fun caller(jwt: Jwt): Caller? {
        val kind = kind(jwt)
        val client = jwt.getClaimAsString("client_id")
        val subject = jwt.subject
        return if (kind != null && client != null && subject != null) Caller(kind, client, subject) else null
    }

    /** Requires a service token carrying [scope]. User tokens on service endpoints get 403. */
    fun service(scope: String): AuthorizationManager<RequestAuthorizationContext> =
        rule(scope) { jwt -> if (kind(jwt) == TokenKind.SERVICE) null else "AUTH_FORBIDDEN" }

    /** Requires a user token carrying [scope]; the caller acts on its own data only (`sub`). Service tokens get 403. */
    fun user(scope: String): AuthorizationManager<RequestAuthorizationContext> =
        rule(scope) { jwt -> if (kind(jwt) == TokenKind.USER) null else "AUTH_FORBIDDEN" }

    /** Requires an ADMIN user token with [scope] and MFA in this authentication (D-V41-28 Kill Switch). */
    fun admin(scope: String): AuthorizationManager<RequestAuthorizationContext> =
        rule(scope) { jwt ->
            val roles = jwt.getClaimAsStringList("roles").orEmpty()
            when {
                kind(jwt) != TokenKind.USER || "ADMIN" !in roles -> "AUTH_FORBIDDEN"
                "mfa" !in jwt.getClaimAsStringList("amr").orEmpty() -> "AUTH_MFA_REQUIRED"
                else -> null
            }
        }

    private fun rule(
        scope: String,
        denial: (Jwt) -> String?,
    ): AuthorizationManager<RequestAuthorizationContext> =
        AuthorizationManager { authentication, context ->
            val token = authentication.get() as? JwtAuthenticationToken
            val hasScope = token?.authorities?.any { it.authority == "SCOPE_$scope" } == true
            val reason =
                when {
                    token == null -> "AUTH_UNAUTHENTICATED"
                    !hasScope -> "AUTH_INSUFFICIENT_SCOPE"
                    else -> denial(token.token)
                }
            if (reason == "AUTH_INSUFFICIENT_SCOPE") context.request.setAttribute(REQUIRED_SCOPE, scope)
            if (reason != null) context.request.setAttribute(DENIAL, reason)
            AuthorizationDecision(reason == null)
        }

    /**
     * Stateless resource server with Problem responses for 401 and 403. [rejected] receives the status,
     * code and the verified caller (null for 401) so services can audit refusals.
     */
    fun configure(
        http: HttpSecurity,
        problems: Problems,
        rejected: (HttpServletRequest, Int, String, Caller?) -> Unit = { _, _, _, _ -> },
        rules: (AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry) -> Unit,
    ): HttpSecurity =
        http
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests(rules)
            .oauth2ResourceServer {
                it.jwt { }
                it.authenticationEntryPoint { request, response, _ ->
                    val challenge =
                        if (request.getHeader("Authorization") == null) "Bearer" else "Bearer error=\"invalid_token\""
                    response.setHeader("WWW-Authenticate", challenge)
                    rejected(request, 401, "AUTH_UNAUTHENTICATED", null)
                    problems.write(request, response, 401, "AUTH_UNAUTHENTICATED")
                }
                it.accessDeniedHandler { request, response, _ ->
                    val scope = request.getAttribute(REQUIRED_SCOPE) as? String
                    val code = request.getAttribute(DENIAL) as? String ?: "AUTH_FORBIDDEN"
                    if (scope != null) {
                        response.setHeader("WWW-Authenticate", "Bearer error=\"insufficient_scope\", scope=\"$scope\"")
                    }
                    val jwt = (SecurityContextHolder.getContext().authentication as? JwtAuthenticationToken)?.token
                    rejected(request, 403, code, jwt?.let(::caller))
                    problems.write(request, response, 403, code)
                }
            }

    internal fun validateClaims(
        jwt: Jwt,
        audience: String,
    ): OAuth2TokenValidatorResult {
        val raw = SignedJWT.parse(jwt.tokenValue).payload.toJSONObject()
        val kid = jwt.headers["kid"] as? String
        val valid =
            !kid.isNullOrBlank() &&
                jwt.audience.orEmpty().contains(audience) &&
                validLifetime(jwt) &&
                raw.nonemptyString("sub") && raw.nonemptyString("client_id") &&
                raw.nonemptyString("jti") && raw["scope"] is String
        return if (valid) {
            OAuth2TokenValidatorResult.success()
        } else {
            OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token"))
        }
    }

    private fun validLifetime(jwt: Jwt): Boolean {
        val issued = jwt.issuedAt
        val expires = jwt.expiresAt
        return issued != null && expires != null &&
            issued <= Instant.now().plusSeconds(CLOCK_SKEW_SECONDS) && expires > issued &&
            expires <= issued.plusSeconds(MAX_LIFETIME_SECONDS)
    }

    private fun Map<String, Any?>.nonemptyString(name: String) =
        (get(name) as? String)?.let { it.isNotBlank() && it.length <= MAX_CLAIM } == true
}
