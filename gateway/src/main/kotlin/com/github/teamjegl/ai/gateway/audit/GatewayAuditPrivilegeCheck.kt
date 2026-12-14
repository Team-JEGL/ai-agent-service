package com.github.teamjegl.ai.gateway.audit

import com.github.teamjegl.ai.shared.AuditDbPrivilegeGuard
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component
import javax.sql.DataSource

/** Verifies at startup that the runtime datasource uses a least-privilege login on `inference_audit`. */
@Component
class GatewayAuditPrivilegeCheck(
    private val dataSource: DataSource,
) : SmartInitializingSingleton {
    override fun afterSingletonsInstantiated() {
        AuditDbPrivilegeGuard.verify(dataSource, AUDIT_TABLE, PURGER_ROLE)
    }

    private companion object {
        const val AUDIT_TABLE = "inference_audit"
        const val PURGER_ROLE = "ai_gateway_audit_purger"
    }
}
