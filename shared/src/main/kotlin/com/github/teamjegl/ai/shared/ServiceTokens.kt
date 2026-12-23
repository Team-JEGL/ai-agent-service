package com.github.teamjegl.ai.shared

/** Raised when no service token can be obtained. Callers fail closed. Never carries a token or a cause. */
class ServiceTokenUnavailable : RuntimeException("Service token unavailable")

/**
 * Outbound service-token port (D-V41-27). [ClientCredentialsTokenProvider] obtains SAS client_credentials
 * tokens; without client credentials the [UNCONFIGURED] port fails closed. Tests bind a test issuer.
 */
fun interface ServiceTokenProvider {
    /** A bearer token for [audience]. Throws [ServiceTokenUnavailable] instead of returning a doubtful token. */
    fun token(audience: String): String

    /**
     * A resource server rejected [token] (401, or a 403 the caller judges persistent). Drops it from any cache so
     * the next call obtains a new one.
     */
    fun invalidate(
        audience: String,
        token: String,
    ) {
        // Stateless providers have nothing to drop.
    }

    companion object {
        /** Used when no client credentials are configured: every outbound call fails closed. */
        val UNCONFIGURED = ServiceTokenProvider { throw ServiceTokenUnavailable() }
    }
}
