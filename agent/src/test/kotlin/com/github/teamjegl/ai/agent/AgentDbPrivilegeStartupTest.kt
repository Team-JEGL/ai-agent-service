package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.shared.TestDatabase
import com.github.teamjegl.ai.shared.TestIssuer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.Banner
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext

/**
 * Verifies that Agent refuses to boot when spring.datasource is given the table owner (migrator),
 * a PostgreSQL superuser, or the audit purger login, and boots cleanly only as the least-privilege
 * app login.
 */
class AgentDbPrivilegeStartupTest {
    private val accounts = AgentTestProperties.accounts()

    @Test
    fun `startup fails when runtime datasource uses migrator table owner account`() {
        assertThatThrownBy {
            boot(accounts.migratorUser, accounts.migratorPassword).close()
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Unsafe DB privileges")
            .hasMessageContaining("ai_admin_audit")
    }

    @Test
    fun `startup fails when runtime datasource uses superuser account`() {
        assertThatThrownBy {
            boot(TestDatabase.user, TestDatabase.password).close()
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Unsafe DB privileges")
            .hasMessageContaining("SUPERUSER")
    }

    @Test
    fun `startup fails when runtime datasource uses audit purger account`() {
        assertThatThrownBy {
            boot(accounts.purgerUser, accounts.purgerPassword).close()
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Unsafe DB privileges")
            .hasMessageContaining("ai_agent_audit_purger")
    }

    @Test
    fun `startup succeeds when runtime datasource uses least-privilege app login`() {
        boot(accounts.appUser, accounts.appPassword).use { context ->
            assertThat(context.isActive).isTrue()
        }
    }

    private fun boot(
        username: String,
        password: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(AgentApplication::class.java)
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .run(
                "--spring.datasource.url=${accounts.url}",
                "--spring.datasource.username=$username",
                "--spring.datasource.password=$password",
                "--spring.flyway.user=${accounts.migratorUser}",
                "--spring.flyway.password=${accounts.migratorPassword}",
                "--ai.agent.security.issuer=${TestIssuer.issuer}",
                "--ai.agent.security.jwk-set-uri=${TestIssuer.jwks}",
                "--ai.agent.expiry-delay-ms=3600000",
            )
}
