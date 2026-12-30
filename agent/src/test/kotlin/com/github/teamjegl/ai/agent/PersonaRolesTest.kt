package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.shared.TestDatabase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException

/**
 * Verifies against PostgreSQL that [TestDatabase] provisions all four agent-only NOLOGIN
 * functional roles (`r19_editor`, `r19_workflow`, `r19_runtime`, `r19_auditor`) with exact
 * least-privilege attributes, memberships, DB CONNECT, and schema USAGE, reconciles drifted
 * roles and grantor-specific grants on re-run, and fails closed if indirect membership remains.
 */
class PersonaRolesTest {
    private val accounts = AgentTestProperties.accounts()

    @Test
    fun `provisions all four r19 roles with expected attributes, memberships, and privileges`() {
        assertExpectedRoleState()
    }

    @Test
    fun `re-running agent role provisioning is idempotent`() {
        TestDatabase.provisionAgentRoles(accounts)
        TestDatabase.provisionAgentRoles(accounts)

        assertExpectedRoleState()
    }

    @Test
    fun `re-running agent role provisioning resets LOGIN roles and revokes grants across grantors`() {
        try {
            DriverManager.getConnection(TestDatabase.url, TestDatabase.user, TestDatabase.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("ALTER ROLE r19_editor LOGIN")
                    stmt.execute("ALTER ROLE r19_auditor LOGIN")
                    stmt.execute("GRANT r19_workflow TO ${accounts.migratorUser} WITH ADMIN TRUE, INHERIT TRUE, SET TRUE")
                    stmt.execute("GRANT r19_editor, r19_runtime, r19_auditor TO ${accounts.migratorUser}")
                    stmt.execute("GRANT r19_editor, r19_auditor TO ${accounts.appUser}")
                    stmt.execute("GRANT r19_runtime TO ${accounts.appUser} WITH ADMIN TRUE, INHERIT TRUE, SET TRUE")
                    stmt.execute("GRANT r19_editor, r19_workflow, r19_runtime, r19_auditor TO ${accounts.purgerUser}")
                    stmt.execute(
                        """
                        DO ${'$'}${'$'}
                        BEGIN
                            EXECUTE format('GRANT CONNECT ON DATABASE %I TO r19_runtime', current_database());
                        END
                        ${'$'}${'$'}
                        """.trimIndent(),
                    )
                }
            }
            // Grant r19_workflow via the migrator account (different grantor from the superuser)
            DriverManager.getConnection(accounts.url, accounts.migratorUser, accounts.migratorPassword).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("GRANT r19_workflow TO ${accounts.appUser}")
                }
            }

            TestDatabase.provisionAgentRoles(accounts)

            assertExpectedRoleState()
        } finally {
            TestDatabase.provisionAgentRoles(accounts)
        }
    }

    @Test
    fun `re-running fails closed when disallowed indirect membership remains`() {
        val groupRole = "tmp_r19_indirect_group"
        try {
            DriverManager.getConnection(TestDatabase.url, TestDatabase.user, TestDatabase.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE ROLE $groupRole NOLOGIN")
                    stmt.execute("GRANT r19_workflow TO $groupRole")
                    stmt.execute("GRANT $groupRole TO ${accounts.appUser}")
                }
            }

            assertThatThrownBy { TestDatabase.provisionAgentRoles(accounts) }
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("Disallowed role membership remains")
                .hasMessageContaining("r19_workflow")
        } finally {
            DriverManager.getConnection(TestDatabase.url, TestDatabase.user, TestDatabase.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP ROLE IF EXISTS $groupRole")
                }
            }
            TestDatabase.provisionAgentRoles(accounts)
        }
    }

    private fun assertExpectedRoleState() {
        assertFunctionalRoleAttributes()
        assertExplicitConnectPrivileges()
        assertMigratorMemberships()
        assertAppLoginMemberships()
        assertPurgerMemberships()
    }

    private fun assertFunctionalRoleAttributes() {
        val rows = queryFunctionalRoles()
        assertThat(rows.map { it.name }).containsExactly("r19_auditor", "r19_editor", "r19_runtime", "r19_workflow")
        rows.forEach { role ->
            assertThat(role.canLogin).describedAs("%s rolcanlogin", role.name).isFalse()
            assertThat(role.isSuperuser).describedAs("%s rolsuper", role.name).isFalse()
            assertThat(role.canCreateDb).describedAs("%s rolcreatedb", role.name).isFalse()
            assertThat(role.canCreateRole).describedAs("%s rolcreaterole", role.name).isFalse()
            assertThat(role.canReplicate).describedAs("%s rolreplication", role.name).isFalse()
            assertThat(role.canBypassRls).describedAs("%s rolbypassrls", role.name).isFalse()
            assertThat(role.hasPublicUsage).describedAs("%s public USAGE", role.name).isTrue()
            assertThat(role.hasPublicCreate).describedAs("%s public CREATE", role.name).isFalse()
        }
    }

    private fun assertExplicitConnectPrivileges() {
        val sql =
            """
            SELECT r.rolname
            FROM pg_database d, LATERAL aclexplode(d.datacl) a
            JOIN pg_roles r ON r.oid = a.grantee
            WHERE d.datname = current_database()
              AND a.privilege_type = 'CONNECT'
              AND r.rolname IN ('r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor')
            ORDER BY r.rolname
            """.trimIndent()
        val granted =
            DriverManager.getConnection(TestDatabase.url, TestDatabase.user, TestDatabase.password).use { conn ->
                conn.prepareStatement(sql).use { stmt ->
                    stmt.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getString("rolname")) }
                    }
                }
            }
        assertThat(granted).containsExactly("r19_auditor", "r19_editor", "r19_workflow")
    }

    private fun queryFunctionalRoles(): List<FunctionalRoleRow> {
        val sql =
            """
            SELECT
                rolname,
                rolcanlogin,
                rolsuper,
                rolcreatedb,
                rolcreaterole,
                rolreplication,
                rolbypassrls,
                has_schema_privilege(rolname, 'public', 'USAGE') AS has_public_usage,
                has_schema_privilege(rolname, 'public', 'CREATE') AS has_public_create
            FROM pg_roles
            WHERE rolname IN ('r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor')
            ORDER BY rolname
            """.trimIndent()
        return DriverManager.getConnection(TestDatabase.url, TestDatabase.user, TestDatabase.password).use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.executeQuery().use(::readFunctionalRoleRows)
            }
        }
    }

    private fun readFunctionalRoleRows(rs: ResultSet): List<FunctionalRoleRow> =
        buildList {
            while (rs.next()) {
                add(
                    FunctionalRoleRow(
                        name = rs.getString("rolname"),
                        canLogin = rs.getBoolean("rolcanlogin"),
                        isSuperuser = rs.getBoolean("rolsuper"),
                        canCreateDb = rs.getBoolean("rolcreatedb"),
                        canCreateRole = rs.getBoolean("rolcreaterole"),
                        canReplicate = rs.getBoolean("rolreplication"),
                        canBypassRls = rs.getBoolean("rolbypassrls"),
                        hasPublicUsage = rs.getBoolean("has_public_usage"),
                        hasPublicCreate = rs.getBoolean("has_public_create"),
                    ),
                )
            }
        }

    private fun assertMigratorMemberships() {
        DriverManager.getConnection(accounts.url, accounts.migratorUser, accounts.migratorPassword).use { conn ->
            assertThat(hasRole(conn, "r19_workflow", "MEMBER WITH ADMIN OPTION")).isTrue()
            assertThat(hasRole(conn, "r19_workflow", "USAGE")).isFalse()
            assertThat(hasRole(conn, "r19_workflow", "SET")).isFalse()
            for (disallowed in listOf("r19_editor", "r19_runtime", "r19_auditor")) {
                assertThat(hasRole(conn, disallowed, "MEMBER"))
                    .describedAs("migrator membership in %s", disallowed)
                    .isFalse()
            }
        }
    }

    private fun assertAppLoginMemberships() {
        DriverManager.getConnection(accounts.url, accounts.appUser, accounts.appPassword).use { conn ->
            assertThat(hasRole(conn, "r19_runtime", "MEMBER")).isTrue()
            assertThat(hasRole(conn, "r19_runtime", "USAGE")).isTrue()
            assertThat(hasRole(conn, "r19_runtime", "SET")).isFalse()
            assertThat(hasRole(conn, "r19_runtime", "MEMBER WITH ADMIN OPTION")).isFalse()
            for (disallowed in listOf("r19_editor", "r19_workflow", "r19_auditor")) {
                assertThat(hasRole(conn, disallowed, "MEMBER"))
                    .describedAs("app_login membership in %s", disallowed)
                    .isFalse()
            }
        }
    }

    private fun assertPurgerMemberships() {
        DriverManager.getConnection(accounts.url, accounts.purgerUser, accounts.purgerPassword).use { conn ->
            for (role in ALL_R19_ROLES) {
                assertThat(hasRole(conn, role, "MEMBER"))
                    .describedAs("purger_login membership in %s", role)
                    .isFalse()
            }
        }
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

    private data class FunctionalRoleRow(
        val name: String,
        val canLogin: Boolean,
        val isSuperuser: Boolean,
        val canCreateDb: Boolean,
        val canCreateRole: Boolean,
        val canReplicate: Boolean,
        val canBypassRls: Boolean,
        val hasPublicUsage: Boolean,
        val hasPublicCreate: Boolean,
    )

    companion object {
        private val ALL_R19_ROLES = listOf("r19_editor", "r19_workflow", "r19_runtime", "r19_auditor")
    }
}
