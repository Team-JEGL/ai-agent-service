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

    private fun permit(
        body: JsonNode?,
        taskId: UUID,
        featureKey: String,
    ): TaskDecision {
        val agentId = parseUuid7(body?.get("agentId")?.asString())
        val sameTask = body?.get("taskId")?.asString() == taskId.toString()
        val sameFeature = body?.get("featureKey")?.asString() == featureKey
        if (agentId == null || !sameTask || !sameFeature) return TaskDecision.Unavailable
        val deadline =
            body
                .get("deadline")
                ?.takeUnless { it.isNull }
                ?.asString()
                ?.let(Instant::parse)
        return TaskDecision.Allowed(TaskContext(taskId, agentId, featureKey, deadline))
    }

    companion object {
        const val AGENT_AUDIENCE = "ai-agent-service"
    }
}
