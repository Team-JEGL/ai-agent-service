package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.shared.ServiceDbAccounts
import com.github.teamjegl.ai.shared.TestClock
import com.github.teamjegl.ai.shared.TestDatabase
import com.github.teamjegl.ai.shared.TestIssuer
import com.github.teamjegl.common.core.UuidV7Generator
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import java.io.File
import java.util.UUID

object AgentTestProperties {
    private val ids = UuidV7Generator()

    fun accounts(): ServiceDbAccounts = TestDatabase.provisionServiceAccounts("ai_agent")

    fun migratorJdbc(): JdbcClient {
        val accounts = accounts()
        return JdbcClient.create(DriverManagerDataSource(accounts.url, accounts.migratorUser, accounts.migratorPassword))
    }

    /**
     * A READY AMC-U1 provisioning row, standing in for an AI user whose auth account and user profile exist.
     * Agent registration refuses users without one.
     */
    fun provisionedUser(): UUID {
        val user = ids.next()
        migratorJdbc()
            .sql(
                """
                INSERT INTO ai_user_provisioning (provisioning_key, approved_config_version, nickname, status, account_id,
                    next_attempt_at, created_at, updated_at, ready_at)
                VALUES (:key, 1, 'fixture_ai', 'READY', :user, now(), now(), now(), now())
                """.trimIndent(),
            ).param("key", "fixture:$user")
            .param("user", user)
            .update()
        return user
    }

    fun register(registry: DynamicPropertyRegistry) {
        val accounts = accounts()
        registry.add("spring.datasource.url") { accounts.url }
        registry.add("spring.datasource.username") { accounts.appUser }
        registry.add("spring.datasource.password") { accounts.appPassword }
        // Cached test contexts share one PostgreSQL: a full idle pool in each would use up its connection slots.
        registry.add("spring.datasource.hikari.minimum-idle") { 1 }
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

/** Validates response bodies against the component schemas of the repository's agent OpenAPI draft. */
object ApiContract {
    private val json =
        com.fasterxml.jackson.databind
            .ObjectMapper()
    private val registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
    private val defs by lazy {
        val yaml =
            com.fasterxml.jackson.databind.ObjectMapper(
                com.fasterxml.jackson.dataformat.yaml
                    .YAMLFactory(),
            )
        val spec = yaml.readTree(File("../contracts/openapi/ai-agent.openapi.yaml"))
        json.readTree(json.writeValueAsString(spec.at("/components/schemas")).replace("#/components/schemas/", "#/\$defs/"))
    }

    fun errors(
        schema: String,
        body: String,
    ): List<String> {
        val document = json.createObjectNode()
        document.put("\$ref", "#/\$defs/$schema")
        document.set<com.fasterxml.jackson.databind.JsonNode>("\$defs", defs)
        return registry.getSchema(document).validate(json.readTree(body)).map { it.toString() }
    }
}
