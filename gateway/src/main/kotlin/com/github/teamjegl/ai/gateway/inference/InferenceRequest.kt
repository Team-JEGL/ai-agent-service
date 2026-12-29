package com.github.teamjegl.ai.gateway.inference

import com.github.teamjegl.ai.gateway.provider.MockProvider
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.ai.shared.parseUuid7
import tools.jackson.databind.JsonNode
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** A request that passed the `AiInferenceRequest` schema checks. */
data class InferenceRequest(
    val taskId: UUID,
    val featureKey: String,
    val modelId: String,
    val input: String,
    val systemInstruction: String? = null,
    val userContext: String? = null,
) {
    /** Stable hash of the semantic body. Formatting or key order changes keep the same hash. */
    fun hash(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        listOf(taskId.toString(), featureKey, modelId, input)
            .plus(
                listOfNotNull(
                    systemInstruction?.let {
                        "system:$it"
                    },
                    userContext?.let { "context:$it" },
                ),
            ).forEach {
                digest.update(it.length.toString().toByteArray())
                digest.update(':'.code.toByte())
                digest.update(it.toByteArray(Charsets.UTF_8))
            }
        return HexFormat.of().formatHex(digest.digest())
    }

    companion object {
        private val featurePattern = Regex("^[a-z][a-z0-9]*([.-][a-z0-9]+)*$")
        private val fields = setOf("taskId", "featureKey", "modelId", "input", "systemInstruction", "userContext")
        private const val MAX_FEATURE = 64
        private const val MAX_INPUT = 8000

        /** Validates [body] and reports every violation with a JSON Pointer. Never echoes input values. */
        fun parse(body: JsonNode?): InferenceRequest {
            if (body == null || !body.isObject) {
                throw ProblemException(400, Problems.VALIDATION_FAILED, listOf(FieldError("", "INVALID_TYPE")))
            }
            val errors = mutableListOf<FieldError>()
            body.propertyNames().filter { it !in fields }.forEach { errors += FieldError("/$it", "UNKNOWN_FIELD") }
            val taskId = taskId(body, errors)
            val featureKey = featureKey(body, errors)
            val modelId = modelId(body, errors)
            val input = input(body, errors, "input")
            val system = body.get("systemInstruction")?.let { input(body, errors, "systemInstruction") }
            val context = body.get("userContext")?.let { input(body, errors, "userContext") }
            val complete = listOf(taskId, featureKey, modelId, input).all { it != null }
            if (errors.isNotEmpty() || !complete) {
                throw ProblemException(400, Problems.VALIDATION_FAILED, errors.distinct())
            }
            return InferenceRequest(
                requireNotNull(taskId),
                requireNotNull(featureKey),
                requireNotNull(modelId),
                requireNotNull(input),
                system,
                context,
            )
        }

        private fun taskId(
            body: JsonNode,
            errors: MutableList<FieldError>,
        ): UUID? = text(body, "taskId", errors)?.let { raw -> parseUuid7(raw) ?: invalid(errors, "taskId") }

        private fun featureKey(
            body: JsonNode,
            errors: MutableList<FieldError>,
        ): String? =
            text(body, "featureKey", errors)?.takeIf { it.length <= MAX_FEATURE && featurePattern.matches(it) }
                ?: invalidIfPresent(body, errors, "featureKey")

        private fun modelId(
            body: JsonNode,
            errors: MutableList<FieldError>,
        ): String? =
            text(body, "modelId", errors)?.let { raw ->
                raw.takeIf { it == MockProvider.MODEL_ID } ?: null.also { errors += FieldError("/modelId", "UNSUPPORTED_VALUE") }
            }

        private fun input(
            body: JsonNode,
            errors: MutableList<FieldError>,
            field: String,
        ): String? =
            text(body, field, errors)?.let { raw ->
                val length = raw.codePointCount(0, raw.length)
                raw.takeIf { length in 1..MAX_INPUT }
                    ?: null.also { errors += FieldError("/$field", if (length == 0) "TOO_SHORT" else "TOO_LONG") }
            }

        private fun text(
            body: JsonNode,
            name: String,
            errors: MutableList<FieldError>,
        ): String? {
            val node = body.get(name)
            return when {
                node == null || node.isNull -> null.also { errors += FieldError("/$name", "REQUIRED") }
                !node.isString -> null.also { errors += FieldError("/$name", "INVALID_TYPE") }
                else -> node.asString()
            }
        }

        private fun invalid(
            errors: MutableList<FieldError>,
            name: String,
        ): UUID? = null.also { errors += FieldError("/$name", "INVALID_FORMAT") }

        private fun invalidIfPresent(
            body: JsonNode,
            errors: MutableList<FieldError>,
            name: String,
        ): String? {
            if (body.get(name)?.isString == true) errors += FieldError("/$name", "INVALID_FORMAT")
            return null
        }
    }
}
