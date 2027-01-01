package com.github.teamjegl.ai.agent.portrait

import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** In-process JSON exchange only. Never serialize the domain request or its internal claim. */
internal class PortraitContractV1(
    private val exchange: (String) -> String,
) : PortraitPort {
    override fun prepare(request: PortraitRequest): PortraitResult {
        val response = exchange(mapper.writeValueAsString(PortraitEnvelopeV1(request).fields))
        return try {
            decode(mapper.readValue(response, Map::class.java))
        } catch (_: JacksonException) {
            PortraitResult.Failure.UNKNOWN
        }
    }

    private fun decode(body: Map<*, *>?): PortraitResult =
        when (body?.get("status")) {
            "default_notify" -> PortraitResult.Failure.entries.find { it.name == body["reason"] }
            "private_preview" -> preview(body)
            "redraw" -> redraw(body)
            else -> null
        } ?: PortraitResult.Failure.UNKNOWN

    private fun redraw(body: Map<*, *>): PortraitResult.NeedsCorrection? {
        if (body.keys != setOf("status", "defect")) return null
        return Defect.entries.find { it.name == body["defect"] }?.let { PortraitResult.NeedsCorrection(it) }
    }

    private fun preview(body: Map<*, *>): PortraitResult.Prepared? {
        if (body.keys != setOf("status", "original_ref", "profile_ref")) return null
        val original = uuid(body["original_ref"])
        val profile = uuid(body["profile_ref"])
        return if (original != null && profile != null) PortraitResult.Prepared(original, profile) else null
    }

    private fun uuid(value: Any?): UUID? =
        try {
            (value as? String)?.let { UUID.fromString(it) }?.takeIf { it.toString() == value }
        } catch (_: IllegalArgumentException) {
            null
        }

    private companion object {
        val mapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build()
    }
}
