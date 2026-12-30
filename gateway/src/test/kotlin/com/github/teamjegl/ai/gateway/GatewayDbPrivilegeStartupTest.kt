package com.github.teamjegl.ai.gateway

import com.github.teamjegl.ai.shared.TestDatabase
import com.github.teamjegl.ai.shared.TestIssuer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import java.sql.DriverManager

class GatewayDbPrivilegeStartupTest {
    private val accounts = GatewayTestProperties.accounts

    @Test
    fun `startup fails when runtime datasource uses table owner account`() {
        assertStartupBlocked(accounts.migratorUser, accounts.migratorPassword, "must not own or inherit owner")
    }

    @Test
    fun `startup fails when runtime datasource uses superuser account`() {
        assertStartupBlocked(TestDatabase.user, TestDatabase.password, "must not be SUPERUSER")
    }

    @Test
    fun `startup fails when runtime datasource uses audit purger account`() {
        assertStartupBlocked(accounts.purgerUser, accounts.purgerPassword, "must not be a member of purger role")
    }

    @Test
    fun `startup succeeds when runtime datasource uses least-privilege app login`() {
        bootWith(accounts.appUser, accounts.appPassword).use { context ->
            assertThat(context.isActive).isTrue()
        }
    }

    @Test
    fun `gateway accounts hold no agent r19 functional roles`() {
        DriverManager.getConnection(TestDatabase.url, TestDatabase.user, TestDatabase.password).use { connection ->
            listOf(accounts.migratorUser, accounts.appUser, accounts.purgerUser).forEach { login ->
                assertThat(heldR19Roles(connection, login))
                    .describedAs("r19 roles held by %s", login)
                    .isEmpty()
            }
        }
    }

    private fun heldR19Roles(
        connection: java.sql.Connection,
        login: String,
    ): List<String> {
        val sql =
            """
            SELECT r.rolname
            FROM pg_auth_members am
            JOIN pg_roles r ON r.oid = am.roleid
            JOIN pg_roles m ON m.oid = am.member
            WHERE m.rolname = ?
              AND r.rolname IN ('r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor')
            """.trimIndent()
        return connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, login)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString("rolname")) }
            }
        }
    }

    private fun assertStartupBlocked(
        username: String,
        password: String,
        expectedReason: String,
    ) {
        assertThatThrownBy { bootWith(username, password).close() }
            .satisfies({ thrown ->
                val root = generateSequence(thrown) { it.cause }.last()
                assertThat(root)
                    .isInstanceOf(IllegalStateException::class.java)
                    .hasMessageContaining(expectedReason)
            })
    }

    private fun bootWith(
        username: String,
        password: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(GatewayApplication::class.java)
            .web(WebApplicationType.SERVLET)
            .run(
                "--server.port=0",
                "--spring.datasource.url=${accounts.url}",
                "--spring.datasource.username=$username",
                "--spring.datasource.password=$password",
                "--spring.datasource.hikari.maximum-pool-size=2",
                "--spring.flyway.user=${accounts.migratorUser}",
                "--spring.flyway.password=${accounts.migratorPassword}",
                "--ai.gateway.security.issuer=${TestIssuer.issuer}",
                "--ai.gateway.security.jwk-set-uri=${TestIssuer.jwks}",
            )
}
