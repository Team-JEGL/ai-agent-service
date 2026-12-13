package com.github.teamjegl.ai.shared

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID

/** Local test issuer. Signs throwaway tokens with an in-memory key; never use outside tests. */
object TestIssuer {
    private val key = RSAKeyGenerator(2048).keyID("test-key").generate()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/jwks") { exchange ->
                val json = JWKSet(key.toPublicJWK()).toString().toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, json.size.toLong())
                exchange.responseBody.use { it.write(json) }
            }
            start()
        }

    val issuer = "http://127.0.0.1:${server.address.port}"
    val jwks = "$issuer/jwks"

    /** A client_credentials style token: `sub == client_id`, no user claims. */
    fun service(
        clientId: String,
        scope: String,
        audience: String,
        overrides: Map<String, Any> = emptyMap(),
    ): String = sign(base(clientId, clientId, scope, audience) + overrides)

    /** A user token. Admins carry the ADMIN role; [mfa] adds `mfa` to `amr`. */
    @Suppress("LongParameterList")
    fun user(
        userId: UUID,
        scope: String,
        audience: String,
        roles: List<String> = listOf("USER"),
        mfa: Boolean = true,
        overrides: Map<String, Any> = emptyMap(),
    ): String {
        val now = Instant.now().epochSecond
        val claims =
            base(userId.toString(), "admin-console", scope, audience) +
                mapOf(
                    "roles" to roles,
                    "sid" to UUID.randomUUID().toString(),
                    "auth_time" to now,
                    "amr" to if (mfa) listOf("pwd", "mfa", "otp") else listOf("pwd"),
                )
        return sign(claims + overrides)
    }

    private fun base(
        subject: String,
        clientId: String,
        scope: String,
        audience: String,
    ): Map<String, Any> {
        val now = Instant.now().epochSecond
        return mapOf(
            "iss" to issuer,
            "sub" to subject,
            "aud" to listOf(audience),
            "exp" to now + 600,
            "iat" to now,
            "jti" to UUID.randomUUID().toString(),
            "scope" to scope,
            "client_id" to clientId,
        )
    }

    private fun sign(claims: Map<String, Any>): String {
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.RS256)
                .keyID(key.keyID)
                .type(JOSEObjectType("at+jwt"))
                .build()
        return JWSObject(header, Payload(claims)).apply { sign(RSASSASigner(key)) }.serialize()
    }
}
