package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.lifecycle.Agent
import com.github.teamjegl.ai.agent.lifecycle.AgentService
import com.github.teamjegl.ai.agent.lifecycle.Extension
import com.github.teamjegl.ai.agent.lifecycle.KillSwitch
import com.github.teamjegl.ai.agent.lifecycle.Registration
import com.github.teamjegl.ai.agent.task.TaskService
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.ai.shared.parseUuid7
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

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
        val fields = Fields(body, setOf("userId", "configVersion", "activeFrom", "activeUntil"))
        val registration =
            Registration(
                fields.uuid("userId"),
                fields.version("configVersion"),
                fields.instant("activeFrom"),
                fields.instant("activeUntil"),
            )
        fields.check()
        if (!registration.activeUntil.isAfter(registration.activeFrom)) {
            throw invalid(listOf(FieldError("/activeUntil", "OUT_OF_RANGE")))
        }
        return view(agents.register(registration))
    }

    @GetMapping("/api/v1/admin/ai/agents/{agentId}")
    fun get(
        @PathVariable agentId: String,
    ) = view(agents.get(id(agentId)))

    @PutMapping("/api/v1/admin/ai/agents/{agentId}/activity-period")
    fun extend(
        @PathVariable agentId: String,
        @RequestBody body: JsonNode,
    ): Map<String, Any?> {
        val fields = Fields(body, setOf("configVersion", "activeUntil"))
        val extension = Extension(fields.version("configVersion"), fields.instant("activeUntil"))
        fields.check()
        return view(agents.extend(id(agentId), extension))
    }

    @PutMapping("/api/v1/admin/ai/agents/{agentId}/kill-switch")
    fun agentKillSwitch(
        @PathVariable agentId: String,
        @RequestBody body: JsonNode,
        @AuthenticationPrincipal jwt: Jwt,
    ): Map<String, Any?> {
        val (engaged, reason) = switch(body)
        return view(agents.setKillSwitch(id(agentId), engaged, reason, UUID.fromString(jwt.subject)))
    }

    @GetMapping("/api/v1/admin/ai/kill-switch")
    fun globalKillSwitch() = view(agents.globalKillSwitch())

    @PutMapping("/api/v1/admin/ai/kill-switch")
    fun setGlobalKillSwitch(
        @RequestBody body: JsonNode,
        @AuthenticationPrincipal jwt: Jwt,
    ): Map<String, Any?> {
        val (engaged, reason) = switch(body)
        return view(agents.setGlobalKillSwitch(engaged, reason, UUID.fromString(jwt.subject)))
    }

    /** Internal: the Gateway's execution-permission check for one task and feature. */
    @GetMapping("/api/v1/internal/ai/tasks/{taskId}/inference-permit")
    fun permit(
        @PathVariable taskId: String,
        @RequestParam featureKey: String,
    ): Map<String, Any?> {
        val task = tasks.permit(id(taskId), featureKey)
        return linkedMapOf(
            "taskId" to task.id.toString(),
            "agentId" to task.agentId.toString(),
            "featureKey" to task.featureKey,
            "deadline" to task.deadline.toString(),
        )
    }

    private fun switch(body: JsonNode): Pair<Boolean, String?> {
        val fields = Fields(body, setOf("engaged", "reason"))
        val engaged = fields.boolean("engaged")
        val reason = fields.optionalText("reason", MAX_REASON)
        fields.check()
        return engaged to reason
    }

    private fun id(raw: String): UUID = parseUuid7(raw) ?: throw ProblemException(404, "RESOURCE_NOT_FOUND")

    private fun view(agent: Agent) =
        linkedMapOf(
            "agentId" to agent.id.toString(),
            "userId" to agent.userId.toString(),
            "status" to agent.status.name,
            "configVersion" to agent.configVersion,
            "activeFrom" to agent.activeFrom.toString(),
            "activeUntil" to agent.activeUntil.toString(),
            "killSwitch" to mapOf("engaged" to agent.killSwitchEngaged, "reason" to agent.killSwitchReason),
            "version" to agent.version,
        )

    private fun view(switch: KillSwitch) =
        linkedMapOf(
            "engaged" to switch.engaged,
            "reason" to switch.reason,
            "changedAt" to switch.changedAt?.toString(),
        )

    /** Collects every field violation before failing. */
    private class Fields(
        private val body: JsonNode,
        allowed: Set<String>,
    ) {
        private val errors = mutableListOf<FieldError>()

        init {
            if (!body.isObject) throw invalid(listOf(FieldError("", "INVALID_TYPE")))
            body.propertyNames().filter { it !in allowed }.forEach { errors += FieldError("/$it", "UNKNOWN_FIELD") }
        }

        fun uuid(name: String): UUID = text(name)?.let(::parseUuid7) ?: fail(name, PLACEHOLDER_ID)

        fun version(name: String): Int {
            val node = body.get(name)
            return if (node != null && node.isInt && node.asInt() >= 1) node.asInt() else fail(name, 1)
        }

        fun instant(name: String): Instant =
            text(name)?.takeIf { it.endsWith("Z") }?.let {
                try {
                    Instant.parse(it)
                } catch (_: DateTimeParseException) {
                    null
                }
            } ?: fail(name, Instant.EPOCH)

        fun boolean(name: String): Boolean = body.get(name)?.takeIf { it.isBoolean }?.asBoolean() ?: fail(name, false)

        fun optionalText(
            name: String,
            max: Int,
        ): String? {
            val node = body.get(name) ?: return null
            if (node.isNull) return null
            return node.takeIf { it.isString && it.asString().length in 1..max }?.asString() ?: fail(name, null)
        }

        fun check() {
            if (errors.isNotEmpty()) throw invalid(errors)
        }

        private fun text(name: String): String? = body.get(name)?.takeIf { it.isString }?.asString()

        private fun <T> fail(
            name: String,
            placeholder: T,
        ): T {
            errors += FieldError("/$name", if (body.get(name) == null) "REQUIRED" else "INVALID_FORMAT")
            return placeholder
        }
    }

    private companion object {
        const val MAX_REASON = 500
        val PLACEHOLDER_ID = UUID(0, 0)

        fun invalid(errors: List<FieldError>) = ProblemException(400, Problems.VALIDATION_FAILED, errors)
    }
}
