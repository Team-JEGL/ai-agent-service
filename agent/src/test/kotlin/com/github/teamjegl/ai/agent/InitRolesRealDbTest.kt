package com.github.teamjegl.ai.agent

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.testcontainers.containers.Container
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException

/**
 * Executes the real `deploy/postgres/init-roles.sh` script inside an isolated PostgreSQL 18.7
 * container (separate from the shared test container) to verify idempotency, NOLOGIN hardening,
 * grantor-aware revocation without CASCADE, DB CONNECT boundaries, final verification checks,
 * and complete isolation of Gateway logins from agent-only `r19_*` roles.
 */
class InitRolesRealDbTest {
    @Test
    fun `init-roles script provisions agent roles cleanly, stays isolated from gateway, and enforces invariants`() {
        assumeTrue(
            System.getenv("AI_TEST_JDBC_URL") == null,
            "Skipped when using an external pre-provisioned PostgreSQL via AI_TEST_JDBC_URL",
        )

        PostgreSQLContainer("postgres:18.7").use { container ->
            container.start()
            container.copyFileToContainer(MountableFile.forHostPath(locateInitRolesScript()), SCRIPT_PATH)

            // Run twice to verify idempotency
            assertThat(runScript(container).exitCode).isEqualTo(0)
            assertThat(runScript(container).exitCode).isEqualTo(0)

            assertFunctionalRoleAttributes(container)
            assertAgentLoginMemberships(container)
            assertGatewayAccountsHaveNoR19Membership(container)
            assertConnectBoundaries(container)
            assertReRunHardensLoginAndRevokesMigratorGrantedRole(container)
            assertIndirectMembershipFailsFinalVerification(container)
            assertDependentGrantFailsWithoutCascade(container)
        }
    }

    private fun assertFunctionalRoleAttributes(container: PostgreSQLContainer) {
        val sql =
            """
            SELECT rolname, rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls,
                   has_database_privilege(rolname, 'ai_agent', 'CONNECT') AS can_connect_agent,
                   has_database_privilege(rolname, 'ai_gateway', 'CONNECT') AS can_connect_gateway,
                   has_schema_privilege(rolname, 'public', 'USAGE') AS has_public_usage,
                   has_schema_privilege(rolname, 'public', 'CREATE') AS has_public_create
            FROM pg_roles
            WHERE rolname IN ('r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor')
            ORDER BY rolname
            """.trimIndent()
        val rows =
            connect(container, "ai_agent", container.username, container.password).use { conn ->
                conn.prepareStatement(sql).use { stmt ->
                    stmt.executeQuery().use(::readRoleRows)
                }
            }
        assertThat(rows.map { it.name }).containsExactly("r19_auditor", "r19_editor", "r19_runtime", "r19_workflow")
        rows.forEach { role ->
            assertThat(role.canLogin).describedAs("%s rolcanlogin", role.name).isFalse()
            assertThat(role.isSuperuser).describedAs("%s rolsuper", role.name).isFalse()
            assertThat(role.canCreateDb).describedAs("%s rolcreatedb", role.name).isFalse()
            assertThat(role.canCreateRole).describedAs("%s rolcreaterole", role.name).isFalse()
            assertThat(role.canReplicate).describedAs("%s rolreplication", role.name).isFalse()
            assertThat(role.canBypassRls).describedAs("%s rolbypassrls", role.name).isFalse()
            assertThat(role.canConnectAgent)
                .describedAs("%s CONNECT on ai_agent", role.name)
                .isEqualTo(role.name != "r19_runtime")
            assertThat(role.canConnectGateway)
                .describedAs("%s CONNECT on ai_gateway", role.name)
                .isFalse()
            assertThat(role.hasPublicUsage).describedAs("%s public USAGE", role.name).isTrue()
            assertThat(role.hasPublicCreate).describedAs("%s public CREATE", role.name).isFalse()
        }
    }

    private fun readRoleRows(rs: ResultSet): List<RoleStateRow> =
        buildList {
            while (rs.next()) {
                add(
                    RoleStateRow(
                        name = rs.getString("rolname"),
                        canLogin = rs.getBoolean("rolcanlogin"),
                        isSuperuser = rs.getBoolean("rolsuper"),
                        canCreateDb = rs.getBoolean("rolcreatedb"),
                        canCreateRole = rs.getBoolean("rolcreaterole"),
                        canReplicate = rs.getBoolean("rolreplication"),
                        canBypassRls = rs.getBoolean("rolbypassrls"),
                        canConnectAgent = rs.getBoolean("can_connect_agent"),
                        canConnectGateway = rs.getBoolean("can_connect_gateway"),
                        hasPublicUsage = rs.getBoolean("has_public_usage"),
                        hasPublicCreate = rs.getBoolean("has_public_create"),
                    ),
                )
            }
        }

    private fun assertAgentLoginMemberships(container: PostgreSQLContainer) {
        connect(container, "ai_agent", "ai_agent_migrator", AG_MIG_PW).use { conn ->
            assertThat(hasRole(conn, "r19_workflow", "MEMBER WITH ADMIN OPTION")).isTrue()
            assertThat(hasRole(conn, "r19_workflow", "USAGE")).isFalse()
            assertThat(hasRole(conn, "r19_workflow", "SET")).isFalse()
            for (role in listOf("r19_editor", "r19_runtime", "r19_auditor")) {
                assertThat(hasRole(conn, role, "MEMBER")).describedAs("migrator in %s", role).isFalse()
            }
        }

        connect(container, "ai_agent", "ai_agent_app_login", AG_APP_PW).use { conn ->
            assertThat(hasRole(conn, "r19_runtime", "MEMBER")).isTrue()
            assertThat(hasRole(conn, "r19_runtime", "USAGE")).isTrue()
            assertThat(hasRole(conn, "r19_runtime", "SET")).isFalse()
            assertThat(hasRole(conn, "r19_runtime", "MEMBER WITH ADMIN OPTION")).isFalse()
            for (role in listOf("r19_editor", "r19_workflow", "r19_auditor")) {
                assertThat(hasRole(conn, role, "MEMBER")).describedAs("app_login in %s", role).isFalse()
            }
        }

        connect(container, "ai_agent", "ai_agent_audit_purger_login", AG_PURGE_PW).use { conn ->
            for (role in ALL_R19_ROLES) {
                assertThat(hasRole(conn, role, "MEMBER")).describedAs("purger_login in %s", role).isFalse()
            }
        }
    }

    private fun assertGatewayAccountsHaveNoR19Membership(container: PostgreSQLContainer) {
        val gatewayAccounts =
            listOf(
                "ai_gateway_migrator" to GW_MIG_PW,
                "ai_gateway_app_login" to GW_APP_PW,
                "ai_gateway_audit_purger_login" to GW_PURGE_PW,
            )
        for ((login, pw) in gatewayAccounts) {
            connect(container, "ai_gateway", login, pw).use { conn ->
                for (role in ALL_R19_ROLES) {
                    assertThat(hasRole(conn, role, "MEMBER"))
                        .describedAs("Gateway login %s must not hold %s (direct or indirect)", login, role)
                        .isFalse()
                }
            }
        }
    }

    private fun assertConnectBoundaries(container: PostgreSQLContainer) {
        val tempLogin = "tmp_r19_workflow_user"
        val tempPassword = "tmp-workflow-password"
        try {
            connect(container, "ai_agent", container.username, container.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE ROLE $tempLogin LOGIN PASSWORD '$tempPassword' IN ROLE r19_workflow")
                }
            }

            assertCanSelectOne(container, "ai_agent", tempLogin, tempPassword)
            assertThatThrownBy {
                connect(container, "ai_gateway", tempLogin, tempPassword).close()
            }.isInstanceOf(SQLException::class.java)
        } finally {
            connect(container, "postgres", container.username, container.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP ROLE IF EXISTS $tempLogin")
                }
            }
        }
    }

    private fun assertCanSelectOne(
        container: PostgreSQLContainer,
        dbName: String,
        username: String,
        password: String,
    ) {
        connect(container, dbName, username, password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT 1").use { rs ->
                    assertThat(rs.next()).isTrue()
                    assertThat(rs.getInt(1)).isEqualTo(1)
                }
            }
        }
    }

    private fun assertReRunHardensLoginAndRevokesMigratorGrantedRole(container: PostgreSQLContainer) {
        connect(container, "ai_agent", container.username, container.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("ALTER ROLE r19_editor LOGIN")
                stmt.execute("GRANT r19_editor, r19_auditor TO ai_agent_app_login")
                stmt.execute("GRANT r19_editor, r19_workflow, r19_runtime, r19_auditor TO ai_agent_audit_purger_login")
            }
        }
        // Grant r19_workflow to ai_agent_app_login BY ai_agent_migrator (distinct grantor)
        connect(container, "ai_agent", "ai_agent_migrator", AG_MIG_PW).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("GRANT r19_workflow TO ai_agent_app_login")
            }
        }

        val reRun = runScript(container)
        assertThat(reRun.exitCode).describedAs("stdout=%s stderr=%s", reRun.stdout, reRun.stderr).isEqualTo(0)
        assertFunctionalRoleAttributes(container)
        assertAgentLoginMemberships(container)
    }

    private fun assertIndirectMembershipFailsFinalVerification(container: PostgreSQLContainer) {
        val groupRole = "tmp_r19_indirect_group"
        try {
            connect(container, "ai_agent", container.username, container.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE ROLE $groupRole NOLOGIN")
                    stmt.execute("GRANT r19_workflow TO $groupRole")
                    stmt.execute("GRANT $groupRole TO ai_agent_app_login")
                }
            }

            val failed = runScript(container)
            assertThat(failed.exitCode).describedAs("expected failure on indirect membership").isNotEqualTo(0)
            assertThat(failed.stderr).contains("Disallowed role membership remains")
        } finally {
            connect(container, "ai_agent", container.username, container.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP ROLE IF EXISTS $groupRole")
                }
            }
            assertThat(runScript(container).exitCode).isEqualTo(0)
        }
    }

    private fun assertDependentGrantFailsWithoutCascade(container: PostgreSQLContainer) {
        val downstream = "tmp_r19_downstream_user"
        try {
            connect(container, "ai_agent", container.username, container.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE ROLE $downstream NOLOGIN")
                    stmt.execute("GRANT r19_workflow TO ai_agent_app_login WITH ADMIN TRUE")
                }
            }
            connect(container, "ai_agent", "ai_agent_app_login", AG_APP_PW).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("GRANT r19_workflow TO $downstream")
                }
            }

            val failed = runScript(container)
            assertThat(failed.exitCode).describedAs("expected failure without CASCADE on dependent grant").isNotEqualTo(0)
        } finally {
            connect(container, "ai_agent", container.username, container.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP ROLE IF EXISTS $downstream")
                }
            }
            assertThat(runScript(container).exitCode).isEqualTo(0)
        }
    }

    private fun runScript(container: PostgreSQLContainer): Container.ExecResult =
        container.execInContainer(
            "env",
            "POSTGRES_USER=${container.username}",
            "PGPASSWORD=${container.password}",
            "AI_GATEWAY_MIGRATION_DB_PASSWORD=$GW_MIG_PW",
            "AI_GATEWAY_DB_PASSWORD=$GW_APP_PW",
            "AI_GATEWAY_AUDIT_PURGE_DB_PASSWORD=$GW_PURGE_PW",
            "AI_AGENT_MIGRATION_DB_PASSWORD=$AG_MIG_PW",
            "AI_AGENT_DB_PASSWORD=$AG_APP_PW",
            "AI_AGENT_AUDIT_PURGE_DB_PASSWORD=$AG_PURGE_PW",
            "bash",
            SCRIPT_PATH,
        )

    private fun connect(
        container: PostgreSQLContainer,
        dbName: String,
        username: String,
        password: String,
    ): Connection {
        val jdbcUrl = "jdbc:postgresql://${container.host}:${container.getMappedPort(PG_PORT)}/$dbName"
        return DriverManager.getConnection(jdbcUrl, username, password)
    }

    private fun hasRole(
        conn: Connection,
        role: String,
        privilege: String,
    ): Boolean =
        conn.prepareStatement("SELECT pg_has_role(current_user, ?, ?)").use { stmt ->
            stmt.setString(1, role)
            stmt.setString(2, privilege)
            stmt.executeQuery().use { rs ->
                assertThat(rs.next()).isTrue()
                rs.getBoolean(1)
            }
        }

    private fun locateInitRolesScript(): Path {
        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null) {
            val candidate = dir.resolve("deploy/postgres/init-roles.sh")
            if (Files.isRegularFile(candidate)) return candidate
            dir = dir.parent
        }
        error("Could not locate deploy/postgres/init-roles.sh from ${Path.of("").toAbsolutePath()}")
    }

    private data class RoleStateRow(
        val name: String,
        val canLogin: Boolean,
        val isSuperuser: Boolean,
        val canCreateDb: Boolean,
        val canCreateRole: Boolean,
        val canReplicate: Boolean,
        val canBypassRls: Boolean,
        val canConnectAgent: Boolean,
        val canConnectGateway: Boolean,
        val hasPublicUsage: Boolean,
        val hasPublicCreate: Boolean,
    )

    companion object {
        private const val PG_PORT = 5432
        private const val SCRIPT_PATH = "/tmp/init-roles.sh"
        private const val GW_MIG_PW = "real-test-gw-mig"
        private const val GW_APP_PW = "real-test-gw-app"
        private const val GW_PURGE_PW = "real-test-gw-purge"
        private const val AG_MIG_PW = "real-test-ag-mig"
        private const val AG_APP_PW = "real-test-ag-app"
        private const val AG_PURGE_PW = "real-test-ag-purge"
        private val ALL_R19_ROLES = listOf("r19_editor", "r19_workflow", "r19_runtime", "r19_auditor")
    }
}
