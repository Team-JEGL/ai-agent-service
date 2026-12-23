package com.github.teamjegl.ai.gateway.task

import com.github.teamjegl.ai.gateway.GatewayProperties
import com.github.teamjegl.ai.shared.Caller
import com.github.teamjegl.ai.shared.ServiceTokenProvider
import com.github.teamjegl.ai.shared.ServiceTokenUnavailable
import com.github.teamjegl.ai.shared.parseUuid7
import org.springframework.http.HttpStatusCode
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/**
 * Reads the execution permit for a task from the Agent module's internal API.
 * Any failure to obtain a definite answer is reported as [TaskDecision.Unavailable] (fail closed).
 */
@Component
class AgentTaskContextClient(
    private val properties: GatewayProperties,
    private val tokens: ServiceTokenProvider,
) : TaskContextResolver {
    private val client =
        RestClient
            .builder()
            .baseUrl(properties.agent.baseUrl)
            .requestFactory(
                SimpleClientHttpRequestFactory().apply {
                    setConnectTimeout(properties.agent.timeout)
                    setReadTimeout(properties.agent.timeout)
                },
            ).build()

    override fun resolve(
        caller: Caller,
        taskId: UUID,
        featureKey: String,
    ): TaskDecision {
        if (caller.clientId !in properties.security.callers) return TaskDecision.Denied("CALLER_NOT_REGISTERED")
        return try {
            val token = tokens.token(AGENT_AUDIENCE)
            client
                .get()
                .uri("/api/v1/internal/ai/tasks/{taskId}/inference-permit?featureKey={featureKey}", taskId, featureKey)
                .header("Authorization", "Bearer $token")
                .exchange { _, response ->
                    val status = response.statusCode
                    if (status.value() == UNAUTHORIZED) tokens.invalidate(AGENT_AUDIENCE, token)
                    when {
                        status.is2xxSuccessful -> permit(response.bodyTo(JsonNode::class.java), taskId, featureKey)
                        denied(status) -> TaskDecision.Denied("TASK_NOT_PERMITTED")
                        else -> TaskDecision.Unavailable
                    }
                }
        } catch (_: RestClientException) {
            TaskDecision.Unavailable
        } catch (_: ServiceTokenUnavailable) {
            TaskDecision.Unavailable
        }
    }

    private fun denied(status: HttpStatusCode) = status.value() == 404 || status.value() == 409

    @Suppress("ReturnCount")
    private fun permit(
        body: JsonNode?,
        taskId: UUID,
        featureKey: String,
    ): TaskDecision {
        if (body == null || !body.isObject) return TaskDecision.Unavailable
        val agentId = text(body, "agentId")?.let(::parseUuid7)
        val sameTask = text(body, "taskId") == taskId.toString()
        val sameFeature = text(body, "featureKey") == featureKey
        if (agentId == null || !sameTask || !sameFeature) return TaskDecision.Unavailable
        val deadline = requiredInstant(body, "deadline") ?: return TaskDecision.Unavailable
        val activeUntil = requiredInstant(body, "activeUntil") ?: return TaskDecision.Unavailable
        val permitExpiresAt = requiredInstant(body, "permitExpiresAt") ?: return TaskDecision.Unavailable
        if (permitExpiresAt.isAfter(deadline) || permitExpiresAt.isAfter(activeUntil)) return TaskDecision.Unavailable
        val agentVersion = requiredLong(body, "agentVersion", min = MIN_AGENT_VERSION) ?: return TaskDecision.Unavailable
        val agentKillSwitchGeneration =
            requiredLong(body, "agentKillSwitchGeneration", min = MIN_GENERATION) ?: return TaskDecision.Unavailable
        val globalKillSwitchGeneration =
            requiredLong(body, "globalKillSwitchGeneration", min = MIN_GENERATION) ?: return TaskDecision.Unavailable
        return TaskDecision.Allowed(
            TaskContext(
                taskId = taskId,
                agentId = agentId,
                featureKey = featureKey,
                deadline = deadline,
                activeUntil = activeUntil,
                permitExpiresAt = permitExpiresAt,
                agentVersion = agentVersion,
                agentKillSwitchGeneration = agentKillSwitchGeneration,
                globalKillSwitchGeneration = globalKillSwitchGeneration,
            ),
        )
    }

    private fun text(
        body: JsonNode,
        field: String,
    ): String? = body.get(field)?.takeIf { it.isString }?.asString()

    private fun requiredInstant(
        body: JsonNode,
        field: String,
    ): Instant? {
        val node = body.get(field)?.takeIf { it.isString } ?: return null
        return runCatching { Instant.parse(node.asString()) }.getOrNull()
    }

    private fun requiredLong(
        body: JsonNode,
        field: String,
        min: Long,
    ): Long? {
        val node = body.get(field)?.takeIf { it.isIntegralNumber && it.canConvertToLong() } ?: return null
        return node.longValue().takeIf { it >= min }
    }

    companion object {
        const val AGENT_AUDIENCE = "ai-agent-service"
        private const val MIN_AGENT_VERSION = 1L
        private const val MIN_GENERATION = 0L
        private const val UNAUTHORIZED = 401
    }
}
