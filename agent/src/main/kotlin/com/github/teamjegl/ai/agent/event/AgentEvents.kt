package com.github.teamjegl.ai.agent.event

import com.github.teamjegl.ai.agent.lifecycle.Agent
import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

const val AGENT_TOPIC = "ai.agent.events"

/** Builds ai.agent.* CloudEvents. Every type carries the required monotonic `data.version` (E1-D09 style). */
object AgentEvents {
    const val CREATED = "ai.agent.created.v1"
    const val OFFLINE = "ai.agent.offline.v1"
    const val REACTIVATED = "ai.agent.reactivated.v1"
    const val SOURCE = "/ai-agent-service"

    fun envelope(
        id: UUID,
        type: String,
        agent: Agent,
        at: Instant,
        correlationId: UUID? = null,
    ): Map<String, Any> {
        val data =
            linkedMapOf<String, Any>(
                "agentId" to agent.id.toString(),
                "userId" to agent.userId.toString(),
                "status" to agent.status.name,
                "configVersion" to agent.configVersion,
                "activeFrom" to agent.activeFrom.toString(),
                "activeUntil" to agent.activeUntil.toString(),
            )
        when (type) {
            CREATED -> {
                data["createdAt"] = at.toString()
            }

            OFFLINE -> {
                data["reason"] = "PERIOD_EXPIRED"
                data["offlineAt"] = at.toString()
            }

            REACTIVATED -> {
                data["reactivatedAt"] = at.toString()
            }

            else -> {
                error("Unsupported agent event: $type")
            }
        }
        data["version"] = agent.version
        return linkedMapOf(
            "specversion" to "1.0",
            "id" to id.toString(),
            "source" to SOURCE,
            "type" to type,
            "subject" to "agent/${agent.id}",
            "time" to at.toString(),
            "datacontenttype" to "application/json",
            "dataschema" to "urn:team-jegl:contracts:ai-agent-service:event:$type",
            "partitionkey" to agent.id.toString(),
            "correlationid" to (correlationId ?: id).toString(),
            "data" to data,
        )
    }
}

/** Appends events in the caller's transaction, together with the state change and version increment. */
@Repository
class AgentOutbox(
    private val jdbc: JdbcClient,
    private val mapper: JsonMapper,
) {
    private val ids = UuidV7Generator()

    @Transactional(propagation = Propagation.MANDATORY)
    fun append(
        type: String,
        agent: Agent,
        at: Instant,
    ): UUID {
        val id = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO ai_agent_outbox (id, partition_key, event_type, aggregate_version, payload, created_at)
                VALUES (:id, :key, :type, :version, :payload, :at)
                """.trimIndent(),
            ).param("id", id)
            .param("key", agent.id)
            .param("type", type)
            .param("version", agent.version)
            .param("payload", mapper.writeValueAsString(AgentEvents.envelope(id, type, agent, at)))
            .param("at", at.atOffset(ZoneOffset.UTC))
            .update()
        return id
    }
}
