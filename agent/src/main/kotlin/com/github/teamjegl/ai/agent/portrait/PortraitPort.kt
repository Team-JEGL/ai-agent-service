package com.github.teamjegl.ai.agent.portrait

import java.util.UUID

internal data class AppearanceKey(
    val personaId: UUID,
    val appearanceVersion: Long,
) {
    init {
        require(appearanceVersion > 0)
    }
}

internal class Appearance(
    val subject: String,
    val pose: String,
    val expression: String,
    val background: String,
) {
    init {
        require(listOf(subject, pose, expression, background).none { it.isBlank() })
    }

    fun matches(other: Appearance): Boolean =
        subject == other.subject && pose == other.pose && expression == other.expression && background == other.background
}

internal enum class Defect { HANDS, FACE, CROPPED_EARS_OR_HAT, TEXT, CIRCLE_OR_FRAME, STYLE }

internal class PrivateInput(
    val appearance: Appearance,
    val correction: Defect?,
)

internal class PortraitRequest(
    val key: AppearanceKey,
    val attempt: Int,
    val approvalId: UUID,
    val inputRef: UUID,
) {
    init {
        require(attempt in 1..2)
    }
}

internal sealed interface PortraitResult {
    // Only after positive safety and quality checks, background removal and circular profile finishing.
    class Prepared(
        val originalRef: UUID,
        val profileRef: UUID,
    ) : PortraitResult

    class NeedsCorrection(
        val defect: Defect,
    ) : PortraitResult

    enum class Failure : PortraitResult { LIMIT, SAFETY, TIMEOUT, UNKNOWN, REJECTED }
}

/** Offline v1 only. image-api owns atomic approval, count and cost reservation before provider submission. */
internal fun interface PortraitPort {
    fun prepare(request: PortraitRequest): PortraitResult
}

internal class Permission(
    val enabled: Boolean = false,
    val approvalId: UUID? = null,
)
