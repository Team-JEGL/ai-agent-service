package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.lifecycle.AgentService
import com.github.teamjegl.ai.agent.lifecycle.Extension
import com.github.teamjegl.ai.agent.lifecycle.Registration
import com.github.teamjegl.ai.agent.task.TaskService
import com.github.teamjegl.ai.shared.FieldError
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

@RestController
class AgentController(
    private val agents: AgentService,
    private val tasks: TaskService,
) {
    @PostMapping("/api/v1/admin/ai/agents")
    @ResponseStatus(HttpStatus.CREATED)
    fun register(
        @RequestBody body: JsonNode,
    ): Map<String, Any?> {
        val fields = RequestFields(body, setOf("userId", "configVersion", "activeFrom", "activeUntil"))
        val registration =
            Registration(
                fields.uuid("userId"),
                fields.version("configVersion"),
                fields.instant("activeFrom"),
                fields.instant("activeUntil"),
            )
        fields.check()
        if (!registration.activeUntil.isAfter(registration.activeFrom)) {
            throw AgentViews.invalid(listOf(FieldError("/activeUntil", "OUT_OF_RANGE")))
        }
        return AgentViews.agent(agents.register(registration))
    }

    @GetMapping("/api/v1/admin/ai/agents/{agentId}")
    fun get(
        @PathVariable agentId: String,
    ): Map<String, Any?> = AgentViews.agent(agents.get(AgentViews.pathUuid(agentId)))

    @PutMapping("/api/v1/admin/ai/agents/{agentId}/activity-period")
    fun extend(
        @PathVariable agentId: String,
        @RequestBody body: JsonNode,
    ): Map<String, Any?> {
        val fields = RequestFields(body, setOf("configVersion", "activeUntil"))
        val extension = Extension(fields.version("configVersion"), fields.instant("activeUntil"))
        fields.check()
        return AgentViews.agent(agents.extend(AgentViews.pathUuid(agentId), extension))
    }

    /** Internal: the Gateway's execution-permission check for one task and feature. */
    @GetMapping("/api/v1/internal/ai/tasks/{taskId}/inference-permit")
    fun permit(
        @PathVariable taskId: String,
        @RequestParam featureKey: String,
    ): Map<String, Any?> {
        val permit = tasks.permit(AgentViews.pathUuid(taskId), featureKey)
        return linkedMapOf(
            "taskId" to permit.taskId.toString(),
            "agentId" to permit.agentId.toString(),
            "featureKey" to permit.featureKey,
            "deadline" to permit.deadline.toString(),
            "activeUntil" to permit.activeUntil.toString(),
            "permitExpiresAt" to permit.permitExpiresAt.toString(),
            "agentVersion" to permit.agentVersion,
            "agentKillSwitchGeneration" to permit.agentKillSwitchGeneration,
            "globalKillSwitchGeneration" to permit.globalKillSwitchGeneration,
        )
    }
}
