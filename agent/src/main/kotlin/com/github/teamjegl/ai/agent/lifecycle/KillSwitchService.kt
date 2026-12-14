package com.github.teamjegl.ai.agent.lifecycle

import com.github.teamjegl.ai.agent.audit.AdminAudit
import com.github.teamjegl.ai.agent.audit.AdminAuditEntry
import com.github.teamjegl.ai.agent.audit.AuditContext
import com.github.teamjegl.ai.shared.FieldError
import com.github.teamjegl.ai.shared.ProblemException
import com.github.teamjegl.ai.shared.Problems
import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/**
 * Kill Switch state transitions and two-person release approval workflow (AMC §2, D-V41-28, V41-C2).
 * Every mutation locks the target row with `FOR UPDATE` and writes `ai_admin_audit` in the exact same
 * `@Transactional` boundary so state and audit commit or roll back atomically.
 */
@Service
class KillSwitchService(
    private val store: AgentStore,
    private val approvals: KillSwitchApprovalStore,
    private val audit: AdminAudit,
    private val clock: Clock,
) {
    private val ids = UuidV7Generator()

    fun global(): KillSwitch = store.globalKillSwitch()

    @Transactional
    fun engageGlobal(
        reasonCode: String,
        context: AuditContext,
    ): KillSwitch {
        requireReasonCode(reasonCode, KillSwitchReasons.STOP)
        val current = store.globalKillSwitch(lock = true)
        if (current.engaged) return current
        val now = clock.instant()
        val nextGeneration = current.generation + 1
        val updated = KillSwitch(true, reasonCode, nextGeneration, context.actorId, now)
        store.setGlobalKillSwitch(updated)
        approvals.revokeOpen(KillSwitchScope.GLOBAL, null)
        audit.record(
            AdminAuditEntry(
                actorId = context.actorId,
                action = ACTION_GLOBAL_ENGAGED,
                targetNamespace = TARGET_NAMESPACE,
                targetType = TARGET_GLOBAL_TYPE,
                targetId = TARGET_GLOBAL_ID,
                reasonCode = reasonCode,
                beforeState = STATE_DISENGAGED,
                afterState = STATE_ENGAGED,
                generation = nextGeneration,
                requestId = context.requestId,
                correlationId = context.correlationId,
            ),
        )
        return updated
    }

    @Transactional
    fun engageAgent(
        agentId: UUID,
        reasonCode: String,
        context: AuditContext,
    ): Agent {
        requireReasonCode(reasonCode, KillSwitchReasons.STOP)
        val agent = store.find(agentId, lock = true) ?: throw AgentProblem.notFound()
        if (agent.killSwitchEngaged) return agent
        val now = clock.instant()
        val nextGeneration = agent.killSwitchGeneration + 1
        store.setAgentKillSwitch(agentId, KillSwitch(true, reasonCode, nextGeneration, context.actorId, now))
        approvals.revokeOpen(KillSwitchScope.AGENT, agentId)
        audit.record(
            AdminAuditEntry(
                actorId = context.actorId,
                action = ACTION_AGENT_ENGAGED,
                targetNamespace = TARGET_NAMESPACE,
                targetType = TARGET_AGENT_TYPE,
                targetId = agentId.toString(),
                reasonCode = reasonCode,
                beforeState = STATE_DISENGAGED,
                afterState = STATE_ENGAGED,
                generation = nextGeneration,
                requestId = context.requestId,
                correlationId = context.correlationId,
            ),
        )
        return agent.copy(
            killSwitchEngaged = true,
            killSwitchReason = reasonCode,
            killSwitchGeneration = nextGeneration,
            updatedAt = now,
        )
    }

    @Transactional
    fun requestGlobalRelease(
        reasonCode: String,
        context: AuditContext,
    ): KillSwitchReleaseApproval {
        requireReasonCode(reasonCode, KillSwitchReasons.RESUME)
        val current = store.globalKillSwitch(lock = true)
        if (!current.engaged) throw AgentProblem.killSwitchNotEngaged()
        val now = clock.instant()
        val approval =
            KillSwitchReleaseApproval(
                id = ids.next(),
                scopeType = KillSwitchScope.GLOBAL,
                agentId = null,
                generation = current.generation,
                reasonCode = reasonCode,
                requestedBy = context.actorId,
                requestedAt = now,
            )
        approvals.insert(approval)
        audit.record(
            AdminAuditEntry(
                actorId = context.actorId,
                action = ACTION_RELEASE_REQUESTED,
                targetNamespace = TARGET_NAMESPACE,
                targetType = TARGET_GLOBAL_TYPE,
                targetId = TARGET_GLOBAL_ID,
                reasonCode = reasonCode,
                beforeState = STATE_ENGAGED,
                afterState = STATE_RELEASE_PENDING,
                approvalRef = approval.id,
                requestedBy = context.actorId,
                generation = current.generation,
                requestId = context.requestId,
                correlationId = context.correlationId,
            ),
        )
        return approval
    }

    @Transactional
    fun requestAgentRelease(
        agentId: UUID,
        reasonCode: String,
        context: AuditContext,
    ): KillSwitchReleaseApproval {
        requireReasonCode(reasonCode, KillSwitchReasons.RESUME)
        val agent = store.find(agentId, lock = true) ?: throw AgentProblem.notFound()
        if (!agent.killSwitchEngaged) throw AgentProblem.killSwitchNotEngaged()
        val now = clock.instant()
        val approval =
            KillSwitchReleaseApproval(
                id = ids.next(),
                scopeType = KillSwitchScope.AGENT,
                agentId = agentId,
                generation = agent.killSwitchGeneration,
                reasonCode = reasonCode,
                requestedBy = context.actorId,
                requestedAt = now,
            )
        approvals.insert(approval)
        audit.record(
            AdminAuditEntry(
                actorId = context.actorId,
                action = ACTION_RELEASE_REQUESTED,
                targetNamespace = TARGET_NAMESPACE,
                targetType = TARGET_AGENT_TYPE,
                targetId = agentId.toString(),
                reasonCode = reasonCode,
                beforeState = STATE_ENGAGED,
                afterState = STATE_RELEASE_PENDING,
                approvalRef = approval.id,
                requestedBy = context.actorId,
                generation = agent.killSwitchGeneration,
                requestId = context.requestId,
                correlationId = context.correlationId,
            ),
        )
        return approval
    }

    @Transactional
    fun approveRelease(
        approvalRef: UUID,
        context: AuditContext,
    ): KillSwitchReleaseApproval {
        val snapshot = approvals.find(approvalRef) ?: throw AgentProblem.notFound()
        val (targetEngaged, targetGeneration) = lockTarget(snapshot.scopeType, snapshot.agentId)
        val approval = approvals.find(approvalRef, lock = true) ?: throw AgentProblem.notFound()
        if (approval.requestedBy == context.actorId) throw AgentProblem.selfApprovalForbidden()
        val valid =
            approval.status == ReleaseApprovalStatus.PENDING &&
                targetEngaged &&
                targetGeneration == approval.generation
        if (!valid) throw AgentProblem.approvalInvalid()
        val now = clock.instant()
        approvals.approve(approval.id, context.actorId, now)
        val approved =
            approval.copy(
                status = ReleaseApprovalStatus.APPROVED,
                approvedBy = context.actorId,
                approvedAt = now,
            )
        audit.record(
            AdminAuditEntry(
                actorId = context.actorId,
                action = ACTION_RELEASE_APPROVED,
                targetNamespace = TARGET_NAMESPACE,
                targetType = targetType(approved),
                targetId = targetId(approved),
                reasonCode = approved.reasonCode,
                beforeState = STATE_RELEASE_PENDING,
                afterState = STATE_RELEASE_APPROVED,
                approvalRef = approved.id,
                requestedBy = approved.requestedBy,
                approvedBy = context.actorId,
                generation = approved.generation,
                requestId = context.requestId,
                correlationId = context.correlationId,
            ),
        )
        return approved
    }

    @Transactional
    fun releaseGlobal(
        reasonCode: String,
        approvalRef: UUID,
        context: AuditContext,
    ): KillSwitch {
        requireReasonCode(reasonCode, KillSwitchReasons.RESUME)
        val current = store.globalKillSwitch(lock = true)
        if (!current.engaged) throw AgentProblem.killSwitchNotEngaged()
        val approval = approvals.find(approvalRef, lock = true)
        if (!isValidForRelease(approval, KillSwitchScope.GLOBAL, null, current.generation, reasonCode)) {
            throw AgentProblem.approvalInvalid()
        }
        val now = clock.instant()
        val validApproval = checkNotNull(approval)
        approvals.consume(validApproval.id, context.actorId, now)
        val updated = KillSwitch(false, reasonCode, current.generation, context.actorId, now)
        store.setGlobalKillSwitch(updated)
        audit.record(
            AdminAuditEntry(
                actorId = context.actorId,
                action = ACTION_GLOBAL_RELEASED,
                targetNamespace = TARGET_NAMESPACE,
                targetType = TARGET_GLOBAL_TYPE,
                targetId = TARGET_GLOBAL_ID,
                reasonCode = reasonCode,
                beforeState = STATE_ENGAGED,
                afterState = STATE_DISENGAGED,
                approvalRef = validApproval.id,
                requestedBy = validApproval.requestedBy,
                approvedBy = validApproval.approvedBy,
                generation = current.generation,
                requestId = context.requestId,
                correlationId = context.correlationId,
            ),
        )
        return updated
    }

    @Transactional
    fun releaseAgent(
        agentId: UUID,
        reasonCode: String,
        approvalRef: UUID,
        context: AuditContext,
    ): Agent {
        requireReasonCode(reasonCode, KillSwitchReasons.RESUME)
        val agent = store.find(agentId, lock = true) ?: throw AgentProblem.notFound()
        if (!agent.killSwitchEngaged) throw AgentProblem.killSwitchNotEngaged()
        val approval = approvals.find(approvalRef, lock = true)
        if (!isValidForRelease(approval, KillSwitchScope.AGENT, agentId, agent.killSwitchGeneration, reasonCode)) {
            throw AgentProblem.approvalInvalid()
        }
        val now = clock.instant()
        val validApproval = checkNotNull(approval)
        approvals.consume(validApproval.id, context.actorId, now)
        store.setAgentKillSwitch(agentId, KillSwitch(false, reasonCode, agent.killSwitchGeneration, context.actorId, now))
        audit.record(
            AdminAuditEntry(
                actorId = context.actorId,
                action = ACTION_AGENT_RELEASED,
                targetNamespace = TARGET_NAMESPACE,
                targetType = TARGET_AGENT_TYPE,
                targetId = agentId.toString(),
                reasonCode = reasonCode,
                beforeState = STATE_ENGAGED,
                afterState = STATE_DISENGAGED,
                approvalRef = validApproval.id,
                requestedBy = validApproval.requestedBy,
                approvedBy = validApproval.approvedBy,
                generation = agent.killSwitchGeneration,
                requestId = context.requestId,
                correlationId = context.correlationId,
            ),
        )
        return agent.copy(killSwitchEngaged = false, killSwitchReason = reasonCode, updatedAt = now)
    }

    private fun lockTarget(
        scope: KillSwitchScope,
        agentId: UUID?,
    ): Pair<Boolean, Long> =
        if (scope == KillSwitchScope.GLOBAL) {
            val global = store.globalKillSwitch(lock = true)
            global.engaged to global.generation
        } else {
            val agent = agentId?.let { store.find(it, lock = true) } ?: throw AgentProblem.notFound()
            agent.killSwitchEngaged to agent.killSwitchGeneration
        }

    private fun isValidForRelease(
        approval: KillSwitchReleaseApproval?,
        scope: KillSwitchScope,
        agentId: UUID?,
        generation: Long,
        reasonCode: String,
    ): Boolean =
        approval != null &&
            approval.status == ReleaseApprovalStatus.APPROVED &&
            approval.scopeType == scope &&
            approval.agentId == agentId &&
            approval.generation == generation &&
            approval.reasonCode == reasonCode &&
            approval.approvedBy != null &&
            approval.approvedBy != approval.requestedBy

    private fun requireReasonCode(
        reasonCode: String,
        allowed: Set<String>,
    ) {
        if (reasonCode !in allowed) {
            throw ProblemException(400, Problems.VALIDATION_FAILED, listOf(FieldError("/reasonCode", "INVALID_VALUE")))
        }
    }

    private fun targetType(approval: KillSwitchReleaseApproval) =
        if (approval.scopeType == KillSwitchScope.GLOBAL) TARGET_GLOBAL_TYPE else TARGET_AGENT_TYPE

    private fun targetId(approval: KillSwitchReleaseApproval) =
        if (approval.scopeType == KillSwitchScope.GLOBAL) TARGET_GLOBAL_ID else approval.agentId.toString()

    private companion object {
        const val TARGET_NAMESPACE = "ai"
        const val TARGET_GLOBAL_TYPE = "kill-switch"
        const val TARGET_AGENT_TYPE = "agent"
        const val TARGET_GLOBAL_ID = "global"

        const val ACTION_GLOBAL_ENGAGED = "GLOBAL_KILL_SWITCH_ENGAGED"
        const val ACTION_AGENT_ENGAGED = "AGENT_KILL_SWITCH_ENGAGED"
        const val ACTION_RELEASE_REQUESTED = "KILL_SWITCH_RELEASE_REQUESTED"
        const val ACTION_RELEASE_APPROVED = "KILL_SWITCH_RELEASE_APPROVED"
        const val ACTION_GLOBAL_RELEASED = "GLOBAL_KILL_SWITCH_RELEASED"
        const val ACTION_AGENT_RELEASED = "AGENT_KILL_SWITCH_RELEASED"

        const val STATE_DISENGAGED = "KILL_SWITCH_DISENGAGED"
        const val STATE_ENGAGED = "KILL_SWITCH_ENGAGED"
        const val STATE_RELEASE_PENDING = "RELEASE_REQUEST_PENDING"
        const val STATE_RELEASE_APPROVED = "RELEASE_REQUEST_APPROVED"
    }
}
