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
    val claimId = UUID.randomUUID()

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

/** Flat private v1 envelope. UUIDs are opaque references, never URLs or prompt text. */
internal class PortraitEnvelopeV1(
    request: PortraitRequest,
) {
    val fields =
        mapOf(
            "persona_id" to request.key.personaId.toString(),
            "appearance_version" to request.key.appearanceVersion,
            "attempt" to request.attempt,
            "approval_id" to request.approvalId.toString(),
            "input_ref" to request.inputRef.toString(),
        )
}

internal enum class ReservationV1 { ACCEPTED, COUNT_LIMIT, AMOUNT_LIMIT, PERSON_LIMIT, MONTH_LIMIT, REDRAW_DENIED }

/** Scripted image-api reservation response. No local ledger or provider client. */
internal class MockImageApiV1(
    private val reserve: (PortraitEnvelopeV1) -> ReservationV1,
    private val provider: PortraitPort,
) : PortraitPort {
    override fun prepare(request: PortraitRequest): PortraitResult =
        when (reserve(PortraitEnvelopeV1(request))) {
            ReservationV1.ACCEPTED -> provider.prepare(request)

            ReservationV1.REDRAW_DENIED -> PortraitResult.Failure.REJECTED

            ReservationV1.COUNT_LIMIT, ReservationV1.AMOUNT_LIMIT,
            ReservationV1.PERSON_LIMIT, ReservationV1.MONTH_LIMIT,
            -> PortraitResult.Failure.LIMIT
        }
}
