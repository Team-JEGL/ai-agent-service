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
        val deadline = optionalInstant(body, "deadline") as? Parsed.Ok ?: return TaskDecision.Unavailable
        val activeUntil = optionalInstant(body, "activeUntil") as? Parsed.Ok ?: return TaskDecision.Unavailable
        val permitExpiresAt = optionalInstant(body, "permitExpiresAt") as? Parsed.Ok ?: return TaskDecision.Unavailable
        val agentVersion = optionalLong(body, "agentVersion") as? Parsed.Ok ?: return TaskDecision.Unavailable
        val agentKillSwitchGeneration =
            optionalLong(body, "agentKillSwitchGeneration") as? Parsed.Ok ?: return TaskDecision.Unavailable
        val globalKillSwitchGeneration =
            optionalLong(body, "globalKillSwitchGeneration") as? Parsed.Ok ?: return TaskDecision.Unavailable
        return TaskDecision.Allowed(
            TaskContext(
                taskId = taskId,
                agentId = agentId,
                featureKey = featureKey,
                deadline = deadline.value,
                activeUntil = activeUntil.value,
                permitExpiresAt = permitExpiresAt.value,
                agentVersion = agentVersion.value,
                agentKillSwitchGeneration = agentKillSwitchGeneration.value,
                globalKillSwitchGeneration = globalKillSwitchGeneration.value,
            ),
        )
    }

    private fun text(
        body: JsonNode,
        field: String,
    ): String? = body.get(field)?.takeIf { it.isString }?.asString()

    private fun optionalInstant(
        body: JsonNode,
        field: String,
    ): Parsed<Instant> {
        val node = body.get(field)
        return when {
            node == null || node.isNull -> Parsed.Ok(null)
            !node.isString -> Parsed.Invalid
            else -> runCatching { Instant.parse(node.asString()) }.fold({ Parsed.Ok(it) }, { Parsed.Invalid })
        }
    }

    private fun optionalLong(
        body: JsonNode,
        field: String,
    ): Parsed<Long> {
        val node = body.get(field)
        return when {
            node == null || node.isNull -> Parsed.Ok(null)
            node.isIntegralNumber && node.canConvertToLong() -> Parsed.Ok(node.longValue())
            else -> Parsed.Invalid
        }
    }

    private sealed interface Parsed<out T> {
        data class Ok<T>(
            val value: T?,
        ) : Parsed<T>

        data object Invalid : Parsed<Nothing>
    }

    companion object {
        const val AGENT_AUDIENCE = "ai-agent-service"
    }
}
