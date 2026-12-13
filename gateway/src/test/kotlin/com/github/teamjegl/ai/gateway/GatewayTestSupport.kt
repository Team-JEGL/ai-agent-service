package com.github.teamjegl.ai.gateway

import com.github.teamjegl.ai.gateway.provider.AiProvider
import com.github.teamjegl.ai.gateway.provider.MockProvider
import com.github.teamjegl.ai.gateway.provider.ProviderOutcome
import com.github.teamjegl.ai.gateway.provider.ProviderRequest
import com.github.teamjegl.ai.gateway.task.TaskContext
import com.github.teamjegl.ai.gateway.task.TaskContextResolver
import com.github.teamjegl.ai.gateway.task.TaskDecision
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestDatabase
import com.github.teamjegl.ai.shared.TestIssuer
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.test.context.DynamicPropertyRegistry
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch

object GatewayTestProperties {
    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url", TestDatabase::url)
        registry.add("spring.datasource.username", TestDatabase::user)
        registry.add("spring.datasource.password", TestDatabase::password)
        registry.add("ai.gateway.security.issuer", TestIssuer::issuer)
        registry.add("ai.gateway.security.jwk-set-uri", TestIssuer::jwks)
        registry.add("ai.gateway.limits.per-agent-per-minute") { 3 }
        registry.add("ai.gateway.limits.per-feature-per-minute") { 1000 }
        registry.add("ai.gateway.limits.per-caller-per-minute") { 1000 }
    }
}

/** Test-only task contexts. Production resolves them from the Agent module. */
class TestTasks : TaskContextResolver {
    val decisions = ConcurrentHashMap<UUID, (Instant) -> TaskDecision>()
    lateinit var clock: Clock

    fun allow(
        taskId: UUID,
        agentId: UUID,
        featureKey: String = "ai-agent.action",
        deadline: Duration? = null,
    ) {
        decisions[taskId] = { now -> TaskDecision.Allowed(TaskContext(taskId, agentId, featureKey, deadline?.let(now::plus))) }
    }

    override fun resolve(
        caller: com.github.teamjegl.ai.shared.Caller,
        taskId: UUID,
        featureKey: String,
    ): TaskDecision = decisions[taskId]?.invoke(clock.instant()) ?: TaskDecision.Denied("UNKNOWN_TASK")
}

/**
 * Test-process fault injection for the Mock Provider (contract: delay and failure are controlled only by
 * the test process, never by request content). Delays stay within the 500 ms fixture bound.
 */
class ScriptedProvider : AiProvider {
    private val mock = MockProvider()
    override val name = "mock"

    @Volatile var delay: Duration = Duration.ZERO

    @Volatile var failure: ProviderOutcome.Unavailable? = null

    /** Blocks only the next call; later calls run freely. */
    val gate =
        java.util.concurrent.atomic
            .AtomicReference<CountDownLatch?>()

    @Volatile var started: CountDownLatch? = null

    @Volatile var interrupted = false

    val calls =
        java.util.concurrent.atomic
            .AtomicInteger()

    fun reset() {
        delay = Duration.ZERO
        failure = null
        gate.set(null)
        started = null
        interrupted = false
        calls.set(0)
    }

    override fun supports(modelId: String) = mock.supports(modelId)

    override fun infer(request: ProviderRequest): ProviderOutcome {
        calls.incrementAndGet()
        started?.countDown()
        try {
            gate.getAndSet(null)?.await()
            if (!delay.isZero) Thread.sleep(delay)
        } catch (exception: InterruptedException) {
            interrupted = true
            throw exception
        }
        return failure ?: mock.infer(request)
    }
}

@TestConfiguration(proxyBeanMethods = false)
class GatewayTestBeans {
    @Bean
    @Primary
    fun testClock() = TestClock()

    @Bean
    @Primary
    fun testTasks(clock: TestClock) = TestTasks().also { it.clock = clock }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    fun scriptedProvider() = ScriptedProvider()
}
