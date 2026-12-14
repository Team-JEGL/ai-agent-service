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
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

object GatewayTestProperties {
    val accounts by lazy { TestDatabase.provisionServiceAccounts("ai_gateway") }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { accounts.url }
        registry.add("spring.datasource.username") { accounts.appUser }
        registry.add("spring.datasource.password") { accounts.appPassword }
        registry.add("spring.flyway.user") { accounts.migratorUser }
        registry.add("spring.flyway.password") { accounts.migratorPassword }
        registry.add("ai.gateway.audit.purge.username") { accounts.purgerUser }
        registry.add("ai.gateway.audit.purge.password") { accounts.purgerPassword }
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
        decisions[taskId] = { now ->
            TaskDecision.Allowed(
                TaskContext(
                    taskId = taskId,
                    agentId = agentId,
                    featureKey = featureKey,
                    deadline = (deadline ?: Duration.ofSeconds(300)).let(now::plus),
                    activeUntil = now.plusSeconds(600),
                    permitExpiresAt = now.plusSeconds(2),
                    agentVersion = 1L,
                    agentKillSwitchGeneration = 0L,
                    globalKillSwitchGeneration = 0L,
                ),
            )
        }
    }

    fun sequence(
        taskId: UUID,
        vararg steps: (Instant) -> TaskDecision,
    ) {
        val index = AtomicInteger()
        decisions[taskId] = { now ->
            val step = index.getAndIncrement().coerceAtMost(steps.lastIndex)
            steps[step](now)
        }
    }

    override fun resolve(
        caller: com.github.teamjegl.ai.shared.Caller,
        taskId: UUID,
        featureKey: String,
    ): TaskDecision = decisions[taskId]?.invoke(clock.instant()) ?: TaskDecision.Denied("UNKNOWN_TASK")
}

/** Delegating virtual-thread executor that can hold queued tasks before start or reject submissions. */
class ControllableExecutor : AbstractExecutorService() {
    private val delegate = Executors.newVirtualThreadPerTaskExecutor()

    val holdBeforeRun = AtomicReference<CountDownLatch?>()
    val submitted = AtomicReference<CountDownLatch?>()

    @Volatile var rejectNext = false

    fun reset() {
        holdBeforeRun.set(null)
        submitted.set(null)
        rejectNext = false
    }

    override fun execute(command: Runnable) {
        if (rejectNext) {
            rejectNext = false
            throw RejectedExecutionException("scripted executor rejection")
        }
        val hold = holdBeforeRun.get()
        if (hold == null) {
            delegate.execute(command)
        } else {
            val notify = submitted.get()
            delegate.execute {
                notify?.countDown()
                try {
                    hold.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@execute
                }
                command.run()
            }
        }
    }

    override fun shutdown() = delegate.shutdown()

    override fun shutdownNow(): MutableList<Runnable> = delegate.shutdownNow()

    override fun isShutdown(): Boolean = delegate.isShutdown

    override fun isTerminated(): Boolean = delegate.isTerminated

    override fun awaitTermination(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = delegate.awaitTermination(timeout, unit)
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

    @Bean(destroyMethod = "close")
    @Primary
    fun controllableExecutor() = ControllableExecutor()
}
