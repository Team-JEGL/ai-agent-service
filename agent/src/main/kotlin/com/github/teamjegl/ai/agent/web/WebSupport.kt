package com.github.teamjegl.ai.agent.web

import com.github.teamjegl.ai.agent.audit.AuditContext
import com.github.teamjegl.ai.agent.lifecycle.Agent
import com.github.teamjegl.ai.agent.lifecycle.KillSwitch
import com.github.teamjegl.ai.agent.lifecycle.KillSwitchReleaseApproval
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.ai.shared.parseUuid7
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.oauth2.jwt.Jwt
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

/** Shared JSON views and request parsing helpers for agent admin endpoints. */
object AgentViews {
    fun agent(agent: Agent): Map<String, Any?> =
        linkedMapOf(
            "agentId" to agent.id.toString(),
            "userId" to agent.userId.toString(),
            "status" to agent.status.name,
            "configVersion" to agent.configVersion,
            "activeFrom" to agent.activeFrom.toString(),
            "activeUntil" to agent.activeUntil.toString(),
            "killSwitch" to
                linkedMapOf(
                    "engaged" to agent.killSwitchEngaged,
                    "reasonCode" to agent.killSwitchReason,
                    "generation" to agent.killSwitchGeneration,
                ),
            "version" to agent.version,
        )

    fun killSwitch(switch: KillSwitch): Map<String, Any?> =
        linkedMapOf(
            "engaged" to switch.engaged,
            "reasonCode" to switch.reasonCode,
            "generation" to switch.generation,
            "changedAt" to switch.changedAt?.toString(),
        )

    fun releaseApproval(approval: KillSwitchReleaseApproval): Map<String, Any?> =
        linkedMapOf(
            "approvalRef" to approval.id.toString(),
            "scopeType" to approval.scopeType.name,
            "agentId" to approval.agentId?.toString(),
            "generation" to approval.generation,
            "reasonCode" to approval.reasonCode,
            "status" to approval.status.name,
            "requestedBy" to approval.requestedBy.toString(),
            "requestedAt" to approval.requestedAt.toString(),
            "approvedBy" to approval.approvedBy?.toString(),
            "approvedAt" to approval.approvedAt?.toString(),
        )

    fun pathUuid(raw: String): UUID = parseUuid7(raw) ?: throw ProblemException(404, "RESOURCE_NOT_FOUND")

    fun auditContext(
        jwt: Jwt,
        request: HttpServletRequest,
    ): AuditContext =
        AuditContext(
            actorId = UUID.fromString(jwt.subject),
            requestId = parseUuid7(request.getHeader("X-Request-Id")),
            correlationId = parseUuid7(request.getHeader("X-Correlation-Id")),
        )

    fun invalid(errors: List<FieldError>) = ProblemException(400, Problems.VALIDATION_FAILED, errors)
}

/** Collects every field violation before failing. */
class RequestFields(
    private val body: JsonNode,
    allowed: Set<String>,
) {
    private val errors = mutableListOf<FieldError>()

    init {
        if (!body.isObject) throw AgentViews.invalid(listOf(FieldError("", "INVALID_TYPE")))
        body.propertyNames().filter { it !in allowed }.forEach { errors += FieldError("/$it", "UNKNOWN_FIELD") }
    }

    fun uuid(name: String): UUID = text(name)?.let(::parseUuid7) ?: fail(name, PLACEHOLDER_ID)

    fun version(name: String): Int {
        val node = body.get(name)
        return if (node != null && node.isInt && node.asInt() >= 1) node.asInt() else fail(name, 1)
    }

    fun positiveLong(name: String): Long {
        val value = body.get(name)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()
        return if (value != null && value >= 1) value else fail(name, 1L)
    }

    /** A required string matching [pattern]. */
    fun matching(
        name: String,
        pattern: Regex,
    ): String = text(name)?.takeIf(pattern::matches) ?: fail(name, "")

    /** An optional, nullable string of at most [maxCodePoints] code points without NUL. */
    fun optionalText(
        name: String,
        maxCodePoints: Int,
    ): String? {
        val node = body.get(name)
        if (node == null || node.isNull) return null
        val value = node.takeIf { it.isString }?.asString()
        val valid = value != null && value.codePointCount(0, value.length) <= maxCodePoints && '\u0000' !in value
        return if (valid) value else fail(name, null)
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

    fun allowedCode(
        name: String,
        allowed: Set<String>,
    ): String {
        val node = body.get(name)
        return when {
            node == null || node.isNull || !node.isString -> fail(name, "")
            node.asString() !in allowed -> failCode(name, "INVALID_VALUE")
            else -> node.asString()
        }
    }

    private fun failCode(
        name: String,
        code: String,
    ): String {
        errors += FieldError("/$name", code)
        return ""
    }

    fun forbidNonNull(name: String) {
        val node = body.get(name)
        if (node != null && !node.isNull) {
            errors += FieldError("/$name", "INVALID_FORMAT")
        }
    }

    fun check() {
        if (errors.isNotEmpty()) throw AgentViews.invalid(errors)
    }

    private fun text(name: String): String? = body.get(name)?.takeIf { it.isString }?.asString()

    private fun <T> fail(
        name: String,
        placeholder: T,
    ): T {
        val node = body.get(name)
        val code = if (node == null || node.isNull) "REQUIRED" else "INVALID_FORMAT"
        errors += FieldError("/$name", code)
        return placeholder
    }

    private companion object {
        val PLACEHOLDER_ID = UUID(0, 0)
    }
}
