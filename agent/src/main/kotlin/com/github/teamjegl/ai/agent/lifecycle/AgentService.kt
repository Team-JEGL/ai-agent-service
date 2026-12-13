package com.github.teamjegl.ai.agent.lifecycle

import com.github.teamjegl.ai.agent.event.AgentEvents
import com.github.teamjegl.ai.agent.event.AgentOutbox
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Registration input. The user must already exist with a prepared profile (AMC-U1 provisioning is later). */
data class Registration(
    val userId: UUID,
    val configVersion: Int,
    val activeFrom: Instant,
    val activeUntil: Instant,
)

/** An approved period extension, tied to a newer (or the same, for a retry) configuration version. */
data class Extension(
    val configVersion: Int,
    val activeUntil: Instant,
)

/**
 * Agent lifecycle: registration (ACTIVE), period expiry (OFFLINE) and reactivation after an approved extension.
 * Each state change, its version increment and the outbox row commit in one transaction.
 * The Kill Switch is an operational stop, separate from the activity period, and emits no lifecycle event.
 */
@Service
class AgentService(
    private val store: AgentStore,
    private val outbox: AgentOutbox,
    private val clock: Clock,
    private val transactions: TransactionTemplate,
) {
    private val ids = UuidV7Generator()

    @Transactional
    fun register(request: Registration): Agent {
        val now = clock.instant()
        if (!now.isBefore(request.activeUntil)) throw AgentProblem.ended()
        val agent =
            Agent(
                id = ids.next(),
                userId = request.userId,
                configVersion = request.configVersion,
                status = AgentStatus.ACTIVE,
                activeFrom = request.activeFrom,
                activeUntil = request.activeUntil,
                killSwitchEngaged = false,
                killSwitchReason = null,
                version = 1,
                createdAt = now,
                updatedAt = now,
            )
        if (!store.insert(agent)) throw AgentProblem.exists()
        outbox.append(AgentEvents.CREATED, agent, now)
        return agent
    }

    fun get(id: UUID): Agent = store.find(id) ?: throw AgentProblem.notFound()

    /**
     * Applies an approved extension. An OFFLINE agent whose new period contains now becomes ACTIVE with the
     * next version and one reactivated event. Retrying the same extension changes nothing.
     */
    @Transactional
    fun extend(
        id: UUID,
        extension: Extension,
    ): Agent {
        val now = clock.instant()
        val agent = store.find(id, lock = true) ?: throw AgentProblem.notFound()
        if (!extension.activeUntil.isAfter(agent.activeFrom)) {
            throw ProblemException(
                400,
                "VALIDATION_FAILED",
                listOf(FieldError("/activeUntil", "OUT_OF_RANGE")),
            )
        }
        val sameRetry = extension.configVersion == agent.configVersion && extension.activeUntil == agent.activeUntil
        if (!sameRetry && extension.configVersion <= agent.configVersion) throw AgentProblem.staleConfig()
        var updated =
            agent.copy(configVersion = extension.configVersion, activeUntil = extension.activeUntil, updatedAt = now)
        val reactivate = agent.status == AgentStatus.OFFLINE && updated.inPeriod(now)
        if (reactivate) updated = updated.copy(status = AgentStatus.ACTIVE, version = agent.version + 1)
        if (updated == agent.copy(updatedAt = now)) return agent
        store.update(updated)
        if (reactivate) outbox.append(AgentEvents.REACTIVATED, updated, now)
        return updated
    }

    /** Moves agents whose period ended to OFFLINE. Accounts, profiles, relations and history are kept. */
    @Scheduled(fixedDelayString = "\${ai.agent.expiry-delay-ms:30000}")
    fun expireDue(): Int {
        var total = 0
        do {
            val batch =
                transactions.execute {
                    val now = clock.instant()
                    val due = store.expiredActive(now, BATCH_SIZE)
                    due.forEach { agent ->
                        val offline = agent.copy(status = AgentStatus.OFFLINE, version = agent.version + 1, updatedAt = now)
                        store.update(offline)
                        outbox.append(AgentEvents.OFFLINE, offline, now)
                    }
                    due.size
                } ?: 0
            total += batch
        } while (batch == BATCH_SIZE)
        return total
    }

    @Transactional
    fun setKillSwitch(
        id: UUID,
        engaged: Boolean,
        reason: String?,
        admin: UUID,
    ): Agent {
        val switch = KillSwitch(engaged, reason.takeIf { engaged }, admin, clock.instant())
        if (!store.setAgentKillSwitch(id, switch)) throw AgentProblem.notFound()
        return get(id)
    }

    fun globalKillSwitch(): KillSwitch = store.globalKillSwitch()

    @Transactional
    fun setGlobalKillSwitch(
        engaged: Boolean,
        reason: String?,
        admin: UUID,
    ): KillSwitch {
        store.setGlobalKillSwitch(KillSwitch(engaged, reason.takeIf { engaged }, admin, clock.instant()))
        return store.globalKillSwitch()
    }

    private companion object {
        const val BATCH_SIZE = 100
    }
}
