package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.AgentProperties
import com.github.teamjegl.ai.agent.lifecycle.KillSwitchReasons
import com.github.teamjegl.ai.agent.lifecycle.KillSwitchService
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.util.UUID

@RestController
class KillSwitchController(
    private val killSwitches: KillSwitchService,
    private val properties: AgentProperties,
) {
    @GetMapping("/api/v1/admin/ai/kill-switch")
    fun globalKillSwitch(): Map<String, Any?> = AgentViews.killSwitch(killSwitches.global())

    @PutMapping("/api/v1/admin/ai/kill-switch")
    fun setGlobalKillSwitch(
        @RequestBody body: JsonNode,
        authentication: JwtAuthenticationToken,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Map<String, Any?> {
        val change = parseChange(body, authentication, response)
        val context = AgentViews.auditContext(authentication.token, request)
        val switch =
            if (change.engaged) {
                killSwitches.engageGlobal(change.reasonCode, context)
            } else {
                killSwitches.releaseGlobal(change.reasonCode, checkNotNull(change.approvalRef), context)
            }
        return AgentViews.killSwitch(switch)
    }

    @PutMapping("/api/v1/admin/ai/agents/{agentId}/kill-switch")
    fun setAgentKillSwitch(
        @PathVariable agentId: String,
        @RequestBody body: JsonNode,
        authentication: JwtAuthenticationToken,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Map<String, Any?> {
        val change = parseChange(body, authentication, response)
        val id = AgentViews.pathUuid(agentId)
        val context = AgentViews.auditContext(authentication.token, request)
        val agent =
            if (change.engaged) {
                killSwitches.engageAgent(id, change.reasonCode, context)
            } else {
                killSwitches.releaseAgent(id, change.reasonCode, checkNotNull(change.approvalRef), context)
            }
        return AgentViews.agent(agent)
    }

    @PostMapping("/api/v1/admin/ai/kill-switch/release-requests")
    @ResponseStatus(HttpStatus.CREATED)
    fun requestGlobalRelease(
        @RequestBody body: JsonNode,
        authentication: JwtAuthenticationToken,
        request: HttpServletRequest,
    ): Map<String, Any?> {
        val fields = RequestFields(body, setOf("reasonCode"))
        val reasonCode = fields.allowedCode("reasonCode", KillSwitchReasons.RESUME)
        fields.check()
        val context = AgentViews.auditContext(authentication.token, request)
        return AgentViews.releaseApproval(killSwitches.requestGlobalRelease(reasonCode, context))
    }

    @PostMapping("/api/v1/admin/ai/agents/{agentId}/kill-switch/release-requests")
    @ResponseStatus(HttpStatus.CREATED)
    fun requestAgentRelease(
        @PathVariable agentId: String,
        @RequestBody body: JsonNode,
        authentication: JwtAuthenticationToken,
        request: HttpServletRequest,
    ): Map<String, Any?> {
        val fields = RequestFields(body, setOf("reasonCode"))
        val reasonCode = fields.allowedCode("reasonCode", KillSwitchReasons.RESUME)
        fields.check()
        val context = AgentViews.auditContext(authentication.token, request)
        return AgentViews.releaseApproval(killSwitches.requestAgentRelease(AgentViews.pathUuid(agentId), reasonCode, context))
    }

    @PostMapping("/api/v1/admin/ai/kill-switch/release-requests/{approvalRef}/approve")
    fun approveRelease(
        @PathVariable approvalRef: String,
        authentication: JwtAuthenticationToken,
        request: HttpServletRequest,
    ): Map<String, Any?> {
        val context = AgentViews.auditContext(authentication.token, request)
        return AgentViews.releaseApproval(killSwitches.approveRelease(AgentViews.pathUuid(approvalRef), context))
    }

    private fun parseChange(
        body: JsonNode,
        authentication: JwtAuthenticationToken,
        response: HttpServletResponse,
    ): SwitchChange {
        if (!body.isObject) throw AgentViews.invalid(listOf(FieldError("", "INVALID_TYPE")))
        val engagedNode = body.get("engaged")
        if (engagedNode == null || !engagedNode.isBoolean) {
            val code = if (engagedNode == null || engagedNode.isNull) "REQUIRED" else "INVALID_FORMAT"
            throw AgentViews.invalid(listOf(FieldError("/engaged", code)))
        }
        val engaged = engagedNode.asBoolean()
        val requiredScope =
            if (engaged) properties.security.adminScope else properties.security.killSwitchReleaseScope
        requireScope(authentication, requiredScope, response)

        val fields = RequestFields(body, setOf("engaged", "reasonCode", "approvalRef"))
        val allowedReasons = if (engaged) KillSwitchReasons.STOP else KillSwitchReasons.RESUME
        val reasonCode = fields.allowedCode("reasonCode", allowedReasons)
        val approvalRef =
            if (engaged) {
                fields.forbidNonNull("approvalRef")
                null
            } else {
                fields.uuid("approvalRef")
            }
        fields.check()
        return SwitchChange(engaged, reasonCode, approvalRef)
    }

    private fun requireScope(
        authentication: JwtAuthenticationToken,
        scope: String,
        response: HttpServletResponse,
    ) {
        val granted = authentication.authorities.any { it.authority == "SCOPE_$scope" }
        if (!granted) {
            response.setHeader("WWW-Authenticate", "Bearer error=\"insufficient_scope\", scope=\"$scope\"")
            throw ProblemException(403, "AUTH_INSUFFICIENT_SCOPE")
        }
    }

    private data class SwitchChange(
        val engaged: Boolean,
        val reasonCode: String,
        val approvalRef: UUID?,
    )
}
