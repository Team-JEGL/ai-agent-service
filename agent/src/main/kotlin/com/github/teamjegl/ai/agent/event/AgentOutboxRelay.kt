package com.github.teamjegl.ai.agent.event

import org.apache.kafka.clients.producer.ProducerRecord
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Publishes ai.agent.events in sequence order. Disabled by default: the AI namespace is not yet in the
 * platform CloudEvent envelope allow-list, so publishing waits for the envelope and source/type registration.
 * A failed send stops the batch so later versions of the same agent are never published first.
 * Redelivery keeps the stored event ID and version.
 */
@Component
@ConditionalOnProperty("ai.agent.kafka.enabled", havingValue = "true")
class AgentOutboxRelay(
    private val jdbc: JdbcClient,
    private val kafka: KafkaTemplate<String, String>,
    private val transactions: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${ai.agent.kafka.relay-delay-ms:500}")
    fun publish(): Int =
        transactions.execute {
            var sent = 0
            for (event in claim()) {
                val record = ProducerRecord(AGENT_TOPIC, event.key, event.payload)
                record.headers().add("content-type", "application/cloudevents+json".toByteArray())
                val delivered =
                    runCatching { kafka.send(record).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS) }.isSuccess
                if (!delivered) {
                    log.warn("Agent outbox send failed for event {}; retry scheduled", event.id)
                    backOff(event.id)
                    break
                }
                markPublished(event.id)
                sent++
            }
            sent
        } ?: 0

    private fun claim(): List<Pending> =
        jdbc
            .sql(
                """
                SELECT id, partition_key, payload FROM ai_agent_outbox event
                WHERE published_at IS NULL AND next_attempt_at <= clock_timestamp()
                  AND NOT EXISTS (
                      SELECT 1 FROM ai_agent_outbox prior
                      WHERE prior.partition_key = event.partition_key
                        AND prior.sequence_number < event.sequence_number
                        AND prior.published_at IS NULL
                  )
                ORDER BY sequence_number
                LIMIT :limit FOR UPDATE SKIP LOCKED
                """.trimIndent(),
            ).param("limit", BATCH_SIZE)
            .query { row, _ ->
                Pending(row.getObject("id", UUID::class.java), row.getString("partition_key"), row.getString("payload"))
            }.list()

    private fun markPublished(id: UUID) {
        jdbc.sql("UPDATE ai_agent_outbox SET published_at = clock_timestamp() WHERE id = :id").param("id", id).update()
    }

    private fun backOff(id: UUID) {
        jdbc
            .sql("UPDATE ai_agent_outbox SET next_attempt_at = clock_timestamp() + interval '5 seconds' WHERE id = :id")
            .param("id", id)
            .update()
    }

    private data class Pending(
        val id: UUID,
        val key: String,
        val payload: String,
    )

    private companion object {
        const val BATCH_SIZE = 16
        const val SEND_TIMEOUT_SECONDS = 10L
    }
}
