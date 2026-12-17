package com.github.teamjegl.ai.gateway.web

import com.github.teamjegl.ai.gateway.inference.InferenceRequest
import com.github.teamjegl.ai.gateway.inference.InferenceService
import com.github.teamjegl.ai.gateway.inference.RequestMeta
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.PlatformTokens
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.ai.shared.parseUuid7
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

@RestController
class InferenceController(
    private val inferences: InferenceService,
) {
    @PostMapping(
        "/api/v1/internal/ai/inferences",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE, MediaType.APPLICATION_PROBLEM_JSON_VALUE],
    )
    fun create(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestHeader(name = IDEMPOTENCY_KEY, required = false) key: String?,
        @RequestBody(required = false) body: JsonNode?,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val idempotencyKey =
            parseUuid7(key) ?: throw ProblemException(
                400,
                Problems.VALIDATION_FAILED,
                listOf(FieldError("#/header/$IDEMPOTENCY_KEY", if (key == null) "REQUIRED" else "INVALID_FORMAT")),
            )
        val parsed = InferenceRequest.parse(body)
        val caller = requireNotNull(PlatformTokens.caller(jwt))
        val response =
            inferences.infer(parsed, RequestMeta(caller, idempotencyKey, Problems.traceId(request), request.requestURI))
        val type = if (response.status < 400) MediaType.APPLICATION_JSON else MediaType.APPLICATION_PROBLEM_JSON
        return ResponseEntity.status(response.status).contentType(type).body(response.body)
    }

    private companion object {
        const val IDEMPOTENCY_KEY = "Idempotency-Key"
    }
}
