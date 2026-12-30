package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.audit.AuditContext
import com.github.teamjegl.ai.agent.gateway.InferenceCall
import com.github.teamjegl.ai.agent.gateway.InferenceResult
import com.github.teamjegl.ai.agent.infodesk.DialogueModel
import com.github.teamjegl.ai.agent.lifecycle.AgentStore
import com.github.teamjegl.ai.agent.lifecycle.KillSwitchService
import com.github.teamjegl.common.core.UuidV7Generator
import org.assertj.core.api.Assertions.assertThat
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Stands in for the Gateway: records the assembled input and answers with [output]. No model is called. */
class RecordingModel : DialogueModel {
    @Volatile var output: String = "Mock inference completed."

    @Volatile var respond: ((InferenceCall) -> InferenceResult)? = null
    val calls = CopyOnWriteArrayList<InferenceCall>()

    override fun infer(call: InferenceCall): InferenceResult {
        calls += call
        return respond?.invoke(call)
            ?: InferenceResult.Completed(UUID.randomUUID(), output, JsonNodeFactory.instance.objectNode())
    }

    fun reset() {
        calls.clear()
        output = "Mock inference completed."
        respond = null
    }
}

@TestConfiguration(proxyBeanMethods = false)
class InfoDeskTestBeans {
    @Bean
    @Primary
    fun recordingModel() = RecordingModel()
}

/** Fake keepers and personas for the info desk. No real AI user setting is used anywhere in tests. */
object InfoDeskFixtures {
    private val ids = UuidV7Generator()
    val dayAgent: UUID = ids.next()
    val nightAgent: UUID = ids.next()
    val dayUser: UUID = ids.next()
    val nightUser: UUID = ids.next()
    private val admin: UUID = ids.next()
    private val approver: UUID = ids.next()
    private val releaser: UUID = ids.next()

    val personaFile: String by lazy {
        val file = Files.createTempFile("fake-personas", ".json")
        file.toFile().deleteOnExit()
        Files.writeString(
            file,
            """
            {"personas":[
              {"key":"fake-day","displayName":"테스트 낮지기","verbalTics":["음~"],"moods":["들뜸"],
               "flaws":["VERBAL_TIC","MOOD","SELF_CORRECTED_SLIP"]},
              {"key":"fake-night","displayName":"테스트 밤지기","verbalTics":["흠"],"flaws":["VERBAL_TIC"]}
            ]}
            """.trimIndent(),
        )
        file.toString()
    }

    /** Injects both fake keepers and their personas. */
    fun registerKeepers(registry: DynamicPropertyRegistry) {
        registry.add("ai.agent.info-desk.personas-path") { personaFile }
        registry.add("ai.agent.info-desk.keepers.DAY_KEEPER.agent-id") { dayAgent.toString() }
        registry.add("ai.agent.info-desk.keepers.DAY_KEEPER.persona-key") { "fake-day" }
        registry.add("ai.agent.info-desk.keepers.NIGHT_KEEPER.agent-id") { nightAgent.toString() }
        registry.add("ai.agent.info-desk.keepers.NIGHT_KEEPER.persona-key") { "fake-night" }
    }

    /** KST wall time on [date] as a UTC instant. */
    fun kst(
        time: String,
        date: String = "2026-12-24",
    ): Instant = Instant.parse("${date}T$time:00+09:00")

    /** Inserts both keeper agents once, active through the test dates. */
    fun ensureKeepers() {
        val jdbc = AgentTestProperties.migratorJdbc()
        listOf(dayAgent to dayUser, nightAgent to nightUser).forEach { (agent, user) ->
            jdbc
                .sql(
                    """
                    INSERT INTO ai_agent (id, user_id, config_version, status, active_from, active_until, version,
                        created_at, updated_at)
                    VALUES (:id, :user, 1, 'ACTIVE', '2026-01-01T00:00:00Z', '2028-01-01T00:00:00Z', 1, now(), now())
                    ON CONFLICT (id) DO NOTHING
                    """.trimIndent(),
                ).param("id", agent)
                .param("user", user)
                .update()
        }
    }

    fun engageGlobal(killSwitches: KillSwitchService) {
        killSwitches.engageGlobal("INCIDENT", AuditContext(admin))
    }

    fun engageAgent(
        killSwitches: KillSwitchService,
        agentId: UUID,
    ) {
        killSwitches.engageAgent(agentId, "INCIDENT", AuditContext(admin))
    }

    fun resetSwitches(
        killSwitches: KillSwitchService,
        agents: AgentStore,
    ) {
        if (killSwitches.global().engaged) {
            val request = killSwitches.requestGlobalRelease("INCIDENT_RESOLVED", AuditContext(admin))
            killSwitches.approveRelease(request.id, AuditContext(approver))
            killSwitches.releaseGlobal("INCIDENT_RESOLVED", request.id, AuditContext(releaser))
        }
        listOf(dayAgent, nightAgent).forEach { agentId ->
            if (agents.find(agentId)?.killSwitchEngaged == true) {
                val request = killSwitches.requestAgentRelease(agentId, "INCIDENT_RESOLVED", AuditContext(admin))
                killSwitches.approveRelease(request.id, AuditContext(approver))
                killSwitches.releaseAgent(agentId, "INCIDENT_RESOLVED", request.id, AuditContext(releaser))
            }
        }
    }
}

/** Minimal HTTP client for the info desk endpoints. */
class InfoDeskHttp(
    private val port: Int,
    private val mapper: ObjectMapper,
) {
    private val http = HttpClient.newHttpClient()

    fun send(
        method: String,
        path: String,
        token: String?,
        body: String? = null,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$path"))
                .header("Content-Type", "application/json")
                .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        token?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body())

    fun assertProblem(
        response: HttpResponse<String>,
        status: Int,
        code: String,
    ) {
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(status)
        assertThat(response.headers().firstValue("Content-Type").get()).startsWith("application/problem+json")
        assertThat(json(response)["code"].asString()).isEqualTo(code)
    }
}
