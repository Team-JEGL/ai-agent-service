package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.event.AGENT_TOPIC
import com.github.teamjegl.ai.agent.event.AgentOutboxRelay
import com.github.teamjegl.ai.agent.lifecycle.AgentService
import com.github.teamjegl.ai.agent.lifecycle.Registration
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.common.core.UuidV7Generator
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture

@SpringBootTest
@Import(AgentTestBeans::class)
class AgentOutboxRelayTest
    @Autowired
    constructor(
        private val agents: AgentService,
        private val db: JdbcClient,
        private val transactions: TransactionTemplate,
        private val clock: TestClock,
    ) {
        private val ids = UuidV7Generator()

        @Test
        @Suppress("UNCHECKED_CAST")
        fun `publishes in sequence order with the agent ID key and retries after a failure`() {
            db.sql("UPDATE ai_agent_outbox SET published_at = clock_timestamp() WHERE published_at IS NULL").update()
            clock.now = Instant.parse("2026-12-14T00:00:10Z")
            val agent =
                agents.register(
                    Registration(ids.next(), 1, clock.instant(), clock.instant() + Duration.ofMinutes(1)),
                )
            clock.advance(Duration.ofMinutes(1))
            agents.expireDue()

            val kafka = Mockito.mock(KafkaTemplate::class.java) as KafkaTemplate<String, String>
            val sent = mutableListOf<ProducerRecord<String, String>>()
            var fail = true
            Mockito.`when`(kafka.send(any<ProducerRecord<String, String>>())).thenAnswer { invocation ->
                val record = invocation.getArgument<ProducerRecord<String, String>>(0)
                if (fail) {
                    fail = false
                    CompletableFuture.failedFuture<SendResult<String, String>>(IllegalStateException("broker down"))
                } else {
                    sent += record
                    CompletableFuture.completedFuture(Mockito.mock(SendResult::class.java) as SendResult<String, String>)
                }
            }
            val relay = AgentOutboxRelay(db, kafka, transactions)

            assertThat(relay.publish()).isZero()
            db.sql("UPDATE ai_agent_outbox SET next_attempt_at = clock_timestamp() WHERE published_at IS NULL").update()
            // One head per agent per pass: a later version waits until the earlier one is published.
            assertThat(relay.publish()).isEqualTo(1)
            assertThat(relay.publish()).isEqualTo(1)
            assertThat(sent.map { it.topic() }).containsOnly(AGENT_TOPIC)
            assertThat(sent.map { it.key() }).containsOnly(agent.id.toString())
            assertThat(sent.map { it.value() }).allMatch { it.contains("\"source\":\"/ai-agent-service\"") }
            assertThat(sent[0].value()).contains("ai.agent.created.v1")
            assertThat(sent[1].value()).contains("ai.agent.offline.v1")
            assertThat(relay.publish()).isZero()
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = AgentTestProperties.register(registry)
        }
    }
