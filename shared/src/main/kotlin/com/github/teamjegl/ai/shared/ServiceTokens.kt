package com.github.teamjegl.ai.shared

/** Raised when no service token can be obtained. Callers fail closed. */
class ServiceTokenUnavailable : RuntimeException("Service token unavailable")

/**
 * Outbound service-token port (D-V41-27). Issuance belongs to auth-service and is not part of this phase,
 * so the default implementation always fails closed. Tests bind a test issuer.
 */
fun interface ServiceTokenProvider {
    fun token(audience: String): String

    companion object {
        /** Used until the SAS client registration contract exists. */
        val UNCONFIGURED = ServiceTokenProvider { throw ServiceTokenUnavailable() }
    }
}
