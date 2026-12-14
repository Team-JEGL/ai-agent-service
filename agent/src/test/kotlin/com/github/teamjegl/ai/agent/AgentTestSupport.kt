package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.shared.ServiceDbAccounts
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestDatabase
import com.github.teamjegl.ai.shared.TestIssuer
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import java.io.File

object AgentTestProperties {
    fun accounts(): ServiceDbAccounts = TestDatabase.provisionServiceAccounts("ai_agent")

    fun migratorJdbc(): JdbcClient {
        val accounts = accounts()
        return JdbcClient.create(DriverManagerDataSource(accounts.url, accounts.migratorUser, accounts.migratorPassword))
    }

    fun register(registry: DynamicPropertyRegistry) {
        val accounts = accounts()
        registry.add("spring.datasource.url") { accounts.url }
        registry.add("spring.datasource.username") { accounts.appUser }
        registry.add("spring.datasource.password") { accounts.appPassword }
        registry.add("spring.flyway.user") { accounts.migratorUser }
        registry.add("spring.flyway.password") { accounts.migratorPassword }
        registry.add("ai.agent.security.issuer", TestIssuer::issuer)
        registry.add("ai.agent.security.jwk-set-uri", TestIssuer::jwks)
        registry.add("ai.agent.expiry-delay-ms") { 3_600_000 }
    }
}

@TestConfiguration(proxyBeanMethods = false)
class AgentTestBeans {
    @Bean
    @Primary
    fun testClock() = TestClock()
}

/** Validates event payloads against the repository's draft event schemas. */
object EventContract {
    private val json =
        com.fasterxml.jackson.databind
            .ObjectMapper()
    private val registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)

    fun errors(
        type: String,
        payload: String,
    ): List<String> {
        val schema = json.readTree(File("../contracts/events/schemas/$type.schema.json"))
        val event = json.readTree(payload)
        val errors = registry.getSchema(schema).validate(event).map { it.toString() }
        val key = event.at(schema.path("x-partition-key").asText()).asText()
        val consistent =
            event.path("partitionkey").asText() == key && event.path("subject").asText().substringAfter('/') == key
        return if (consistent) errors else errors + "aggregate ID must match partitionkey and subject"
    }
}
