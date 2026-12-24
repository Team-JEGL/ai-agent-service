package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.agent.infodesk.HandoffConsent
import com.github.teamjegl.ai.agent.infodesk.HandoffItemType
import com.github.teamjegl.ai.agent.infodesk.HandoffMemoService
import com.github.teamjegl.ai.agent.infodesk.VillageClock
import com.github.teamjegl.ai.agent.lifecycle.AgentStore
import com.github.teamjegl.ai.shared.FieldError
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.util.UUID

/**
 * Info desk for signed-in users (called through the BFF with the user's token). Every handoff route acts on the
 * caller's own data only (`sub`); there is no user ID in the path.
 */
@RestController
class InfoDeskController(
    private val villageClock: VillageClock,
    private val memos: HandoffMemoService,
    private val agents: AgentStore,
    private val properties: AgentProperties,
    private val clock: Clock,
) {
    /** The village clock phase and the keeper on duty now (Duet-D75). */
    @GetMapping("/api/v1/ai/info-desk/shift")
    fun shift(): Map<String, Any?> {
        val shift = villageClock.shiftAt(clock.instant())
        val keeperUser = properties.infoDesk.keepers[shift.role]?.let { agents.find(it.agentId)?.userId }
        return linkedMapOf(
            "phase" to shift.phase.phase.name,
            "phaseStartsAt" to shift.phase.startsAt.toString(),
            "phaseEndsAt" to shift.phase.endsAt.toString(),
            "keeperRole" to shift.role.name,
            "keeperUserId" to keeperUser?.toString(),
            "shiftStartsAt" to shift.startsAt.toString(),
            "shiftEndsAt" to shift.endsAt.toString(),
            "timeZone" to properties.infoDesk.zone.id,
        )
    }

    @GetMapping("/api/v1/ai/info-desk/handoff-consent")
    fun consent(
        @AuthenticationPrincipal jwt: Jwt,
    ): Map<String, Any?> = consentView(memos.consent(user(jwt)))

    @PutMapping("/api/v1/ai/info-desk/handoff-consent")
    fun agree(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestBody body: JsonNode,
    ): Map<String, Any?> {
        val fields = RequestFields(body, setOf("itemTypes"))
        fields.check()
        val types = itemTypes(body.get("itemTypes"))
        return consentView(memos.agree(user(jwt), types))
    }

    /** Withdraws consent and deletes every handoff memo of the caller at once. */
    @DeleteMapping("/api/v1/ai/info-desk/handoff-consent")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun withdraw(
        @AuthenticationPrincipal jwt: Jwt,
    ) = memos.withdraw(user(jwt))

    @GetMapping("/api/v1/ai/info-desk/handoff-memos")
    fun memos(
        @AuthenticationPrincipal jwt: Jwt,
    ): Map<String, Any?> =
        linkedMapOf(
            "items" to
                memos.memosOf(user(jwt)).map {
                    linkedMapOf(
                        "itemType" to it.itemType.name,
                        "content" to it.content,
                        "fromRole" to it.fromRole.name,
                        "toRole" to it.toRole.name,
                        "createdAt" to it.createdAt.toString(),
                        "expiresAt" to it.expiresAt.toString(),
                    )
                },
        )

    @DeleteMapping("/api/v1/ai/info-desk/handoff-memos")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteMemos(
        @AuthenticationPrincipal jwt: Jwt,
    ) {
        memos.deleteMemosOf(user(jwt))
    }

    private fun itemTypes(node: JsonNode?): Set<HandoffItemType> {
        val error =
            when {
                node == null || node.isNull -> "REQUIRED"
                !node.isArray || node.isEmpty -> "INVALID_FORMAT"
                else -> null
            }
        if (error != null) throw AgentViews.invalid(listOf(FieldError("/itemTypes", error)))
        val values = (0 until node!!.size()).map { node.get(it) }
        val invalid =
            values.indices.filter { index ->
                val value = values[index]
                !value.isString || HandoffItemType.entries.none { it.name == value.asString() }
            }
        if (invalid.isNotEmpty()) throw AgentViews.invalid(invalid.map { FieldError("/itemTypes/$it", "INVALID_VALUE") })
        val types = values.map { HandoffItemType.valueOf(it.asString()) }
        if (types.toSet().size != types.size) throw AgentViews.invalid(listOf(FieldError("/itemTypes", "DUPLICATE")))
        return types.toSet()
    }

    private fun consentView(consent: HandoffConsent?): Map<String, Any?> =
        linkedMapOf(
            "featureEnabled" to memos.enabled,
            "consented" to (consent != null),
            "itemTypes" to
                consent
                    ?.itemTypes
                    ?.map { it.name }
                    ?.sorted()
                    .orEmpty(),
            "consentedAt" to consent?.consentedAt?.toString(),
            "updatedAt" to consent?.updatedAt?.toString(),
        )

    private fun user(jwt: Jwt): UUID = UUID.fromString(jwt.subject)
}
