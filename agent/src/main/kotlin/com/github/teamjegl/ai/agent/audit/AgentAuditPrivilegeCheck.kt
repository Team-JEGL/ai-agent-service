package com.github.teamjegl.ai.agent.audit

import com.github.teamjegl.ai.shared.AuditDbPrivilegeGuard
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component
import javax.sql.DataSource

/**
 * Startup guard (D-V41-28): verifies after Flyway migrations complete that the runtime datasource
 * connects as the least-privilege app login rather than a superuser, table owner, or audit purger.
 */
@Component
class AgentAuditPrivilegeCheck(
    private val dataSource: DataSource,
) : SmartInitializingSingleton {
    override fun afterSingletonsInstantiated() {
        AuditDbPrivilegeGuard.verify(dataSource, AUDIT_TABLE, PURGER_ROLE)
    }

    companion object {
        const val AUDIT_TABLE = "ai_admin_audit"
        const val PURGER_ROLE = "ai_agent_audit_purger"
    }
}
