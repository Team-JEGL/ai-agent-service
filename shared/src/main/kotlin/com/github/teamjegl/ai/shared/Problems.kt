package com.github.teamjegl.ai.shared

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import org.springframework.beans.TypeMismatchException
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import tools.jackson.databind.ObjectMapper
import java.util.Locale
import java.util.UUID

/** One RFC 6901 pointer with a stable reason code. */
data class FieldError(
    val pointer: String,
    val code: String,
)

/** A failure that maps to one platform Problem response. Never carries request input or internal causes. */
open class ProblemException(
    val status: Int,
    val code: String,
    val errors: List<FieldError> = emptyList(),
    val retryAfterSeconds: Long? = null,
    val title: String? = null,
) : RuntimeException(code)

/** Writes RFC 9457 Problem Details with the platform extensions (code, traceId, errors). */
@Order(-1)
@RestControllerAdvice
class Problems(
    private val mapper: ObjectMapper,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(Exception::class)
    fun handle(
        failure: Exception,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        when (failure) {
            is ProblemException -> {
                failure.retryAfterSeconds?.let { response.setHeader("Retry-After", it.toString()) }
                write(request, response, failure.status, failure.code, failure.errors, failure.title)
            }

            is MissingRequestHeaderException -> {
                val error = FieldError("#/header/${failure.headerName}", "REQUIRED")
                write(request, response, 400, VALIDATION_FAILED, listOf(error))
            }

            is HttpMessageNotReadableException, is TypeMismatchException -> {
                write(request, response, 400, VALIDATION_FAILED)
            }

            is ErrorResponse -> {
                failure.headers.forEach { name, values -> values.forEach { response.addHeader(name, it) } }
                val status = failure.statusCode.value()
                write(request, response, status, requestCodes[status] ?: "REQUEST_REJECTED")
            }

            else -> {
                logger.error("Unhandled request failure", failure)
                write(request, response, 500, "INTERNAL_ERROR")
            }
        }
    }

    @Suppress("LongParameterList")
    fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
        status: Int,
        code: String,
        errors: List<FieldError> = emptyList(),
        title: String? = null,
    ) {
        val traceId = traceId(request)
        logger
            .atLevel(if (status >= 500) Level.WARN else Level.DEBUG)
            .log("AI response status={} code={} traceId={}", status, code, traceId)
        val body = problem(status, code, request.requestURI, traceId, errors, title)
        response.status = status
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        mapper.writeValue(response.outputStream, body)
    }

    companion object {
        const val VALIDATION_FAILED = "VALIDATION_FAILED"
        private val traceparent = Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
        private val requestCodes =
            mapOf(
                400 to VALIDATION_FAILED,
                404 to "RESOURCE_NOT_FOUND",
                405 to "METHOD_NOT_ALLOWED",
                406 to "NOT_ACCEPTABLE",
                415 to "UNSUPPORTED_MEDIA_TYPE",
            )

        /** The W3C trace ID of the request, or a fresh random one. */
        fun traceId(request: HttpServletRequest): String =
            request
                .getHeader("traceparent")
                ?.takeIf { it.matches(traceparent) }
                ?.substring(3, 35)
                ?.takeUnless { it.all { digit -> digit == '0' } }
                ?: UUID.randomUUID().toString().replace("-", "")

        @Suppress("LongParameterList")
        fun problem(
            status: Int,
            code: String,
            instance: String,
            traceId: String,
            errors: List<FieldError> = emptyList(),
            title: String? = null,
        ): Map<String, Any> {
            val body =
                linkedMapOf<String, Any>(
                    "type" to "urn:team-jegl:problem:" + code.lowercase(Locale.ROOT).replace('_', '-'),
                    "title" to (title ?: HttpStatus.resolve(status)?.reasonPhrase ?: "Request failed"),
                    "status" to status,
                    "instance" to instance,
                    "code" to code,
                    "traceId" to traceId,
                )
            if (errors.isNotEmpty()) body["errors"] = errors.map { mapOf("pointer" to it.pointer, "code" to it.code) }
            return body
        }
    }
}
