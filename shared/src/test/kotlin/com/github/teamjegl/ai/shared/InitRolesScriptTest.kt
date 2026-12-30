package com.github.teamjegl.ai.shared

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit

class InitRolesScriptTest {
    @TempDir
    lateinit var tempDir: Path

    private data class PsqlInvocation(
        val args: String,
        val sql: String,
    )

    private data class ScriptResult(
        val exitCode: Int,
        val stderr: String,
        val invocations: List<PsqlInvocation>,
    ) {
        val psqlCalls: Int get() = invocations.size
    }

    @Test
    fun `accepts login names at exact 63 UTF-8 byte boundary for ASCII and multibyte characters`() {
        val ascii63 = "a".repeat(MAX_IDENTIFIER_BYTES)
        val utf8Bytes63 = "가".repeat(KOREAN_CHARS_FOR_63_BYTES)
        assertThat(ascii63.toByteArray(Charsets.UTF_8)).hasSize(MAX_IDENTIFIER_BYTES)
        assertThat(utf8Bytes63.toByteArray(Charsets.UTF_8)).hasSize(MAX_IDENTIFIER_BYTES)

        val result =
            runInitRoles(
                mapOf(
                    "AI_GATEWAY_MIGRATION_DB_USER" to ascii63,
                    "AI_GATEWAY_AUDIT_PURGE_DB_USER" to utf8Bytes63,
                ),
            )

        assertThat(result.exitCode).describedAs("stderr=%s", result.stderr).isEqualTo(0)
        assertThat(result.psqlCalls).isEqualTo(EXPECTED_PSQL_CALLS)
    }

    @Test
    fun `rejects 64-byte ASCII and over-63-byte UTF-8 login names before calling psql`() {
        val ascii64 = "a".repeat(OVER_LIMIT_BYTES)
        val utf8Bytes64 = "a".repeat(ASCII_PREFIX_FOR_64_BYTES) + "가"
        val utf8Bytes66 = "가".repeat(KOREAN_CHARS_FOR_66_BYTES)
        assertThat(ascii64.toByteArray(Charsets.UTF_8)).hasSize(OVER_LIMIT_BYTES)
        assertThat(utf8Bytes64.toByteArray(Charsets.UTF_8)).hasSize(OVER_LIMIT_BYTES)
        assertThat(utf8Bytes66.toByteArray(Charsets.UTF_8)).hasSize(UTF8_66_BYTES)

        listOf(
            "AI_GATEWAY_MIGRATION_DB_USER" to ascii64,
            "AI_GATEWAY_DB_USER" to utf8Bytes64,
            "AI_AGENT_AUDIT_PURGE_DB_USER" to utf8Bytes66,
        ).forEach { (envVar, value) ->
            val result = runInitRoles(mapOf(envVar to value))
            assertThat(result.exitCode).describedAs("envVar=%s", envVar).isNotEqualTo(0)
            assertThat(result.psqlCalls).describedAs("envVar=%s", envVar).isEqualTo(0)
            assertThat(result.stderr).contains("63-byte")
        }
    }

    @Test
    fun `rejects two distinct logins sharing the same 63-byte prefix before calling psql`() {
        val prefix63 = "a".repeat(MAX_IDENTIFIER_BYTES)

        val bothOver63 =
            runInitRoles(
                mapOf(
                    "AI_GATEWAY_MIGRATION_DB_USER" to "${prefix63}_mig",
                    "AI_GATEWAY_AUDIT_PURGE_DB_USER" to "${prefix63}_prg",
                ),
            )
        assertThat(bothOver63.exitCode).isNotEqualTo(0)
        assertThat(bothOver63.psqlCalls).isEqualTo(0)
        assertThat(bothOver63.stderr).contains("63-byte")

        val exactAndExtended =
            runInitRoles(
                mapOf(
                    "AI_GATEWAY_MIGRATION_DB_USER" to prefix63,
                    "AI_GATEWAY_AUDIT_PURGE_DB_USER" to "${prefix63}x",
                ),
            )
        assertThat(exactAndExtended.exitCode).isNotEqualTo(0)
        assertThat(exactAndExtended.psqlCalls).isEqualTo(0)
        assertThat(exactAndExtended.stderr).contains("63-byte")
    }

    @Test
    fun `rejects login names colliding with agent r19 functional roles before calling psql`() {
        val r19Roles = listOf("r19_editor", "r19_workflow", "r19_runtime", "r19_auditor")
        val loginEnvVars =
            listOf(
                "AI_GATEWAY_MIGRATION_DB_USER",
                "AI_GATEWAY_DB_USER",
                "AI_GATEWAY_AUDIT_PURGE_DB_USER",
                "AI_AGENT_MIGRATION_DB_USER",
                "AI_AGENT_DB_USER",
                "AI_AGENT_AUDIT_PURGE_DB_USER",
            )

        for (role in r19Roles) {
            for (envVar in loginEnvVars) {
                val result = runInitRoles(mapOf(envVar to role))
                assertThat(result.exitCode).describedAs("envVar=%s role=%s", envVar, role).isNotEqualTo(0)
                assertThat(result.psqlCalls).describedAs("envVar=%s role=%s", envVar, role).isEqualTo(0)
                assertThat(result.stderr)
                    .describedAs("envVar=%s role=%s", envVar, role)
                    .contains("collision")
                    .contains(role)
            }
        }
    }

    @Test
    fun `provisions r19 roles only for ai_agent and never for ai_gateway`() {
        val result = runInitRoles(emptyMap())

        assertThat(result.exitCode).describedAs("stderr=%s", result.stderr).isEqualTo(0)
        assertThat(result.psqlCalls).isEqualTo(EXPECTED_PSQL_CALLS)

        val gatewayCalls = result.invocations.take(2)
        gatewayCalls.forEach { call ->
            assertThat(call.sql).doesNotContain("r19_")
            assertThat(call.args).doesNotContain("r19_")
        }

        val agentRolesCall = result.invocations.last()
        assertThat(agentRolesCall.args)
            .contains("--dbname ai_agent")
            .contains("-v db_name=ai_agent")
            .contains("-v migrator_user=ai_agent_migrator")
            .contains("-v app_user=ai_agent_app_login")
            .contains("-v purger_user=ai_agent_audit_purger_login")
        assertThat(agentRolesCall.sql)
            .contains("'r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor'")
            .contains("CREATE ROLE %I NOLOGIN")
            .contains("ALTER ROLE %I NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS")
            .contains("REVOKE %I FROM %I GRANTED BY %I")
            .contains("GRANT r19_workflow TO %I WITH ADMIN TRUE, INHERIT FALSE, SET FALSE")
            .contains("GRANT r19_runtime TO %I WITH ADMIN FALSE, INHERIT TRUE, SET FALSE")
            .contains("GRANT CONNECT ON DATABASE %I TO r19_editor, r19_workflow, r19_auditor")
            .contains("REVOKE CONNECT ON DATABASE %I FROM r19_runtime")
            .contains("GRANT USAGE ON SCHEMA public TO r19_editor, r19_workflow, r19_runtime, r19_auditor")
            .contains("pg_has_role(m.oid, r.oid, 'MEMBER')")
            .contains("pg_has_role(m.oid, 'r19_workflow', 'MEMBER WITH ADMIN OPTION')")
            .doesNotContain("CASCADE")
    }

    @Test
    fun `running init-roles script twice emits identical psql calls`() {
        val first = runInitRoles(emptyMap())
        val second = runInitRoles(emptyMap())

        assertThat(first.exitCode).describedAs("stderr=%s", first.stderr).isEqualTo(0)
        assertThat(second.exitCode).describedAs("stderr=%s", second.stderr).isEqualTo(0)
        assertThat(first.psqlCalls).isEqualTo(EXPECTED_PSQL_CALLS)
        assertThat(second.invocations).isEqualTo(first.invocations)
    }

    private fun runInitRoles(overrides: Map<String, String>): ScriptResult {
        val caseDir = Files.createTempDirectory(tempDir, "case")
        val callsDir = Files.createDirectory(caseDir.resolve("calls"))
        val countFile = caseDir.resolve("count")
        val mockPsql = createMockPsql(caseDir, callsDir, countFile)

        val script = locateInitRolesScript()
        val processBuilder =
            ProcessBuilder("bash", script.toAbsolutePath().toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val env = processBuilder.environment()
        listOf(
            "AI_GATEWAY_DB_NAME",
            "AI_GATEWAY_MIGRATION_DB_USER",
            "AI_GATEWAY_DB_USER",
            "AI_GATEWAY_AUDIT_PURGE_DB_USER",
            "AI_AGENT_DB_NAME",
            "AI_AGENT_MIGRATION_DB_USER",
            "AI_AGENT_DB_USER",
            "AI_AGENT_AUDIT_PURGE_DB_USER",
        ).forEach(env::remove)
        env["PSQL_BIN"] = mockPsql.toAbsolutePath().toString()
        env["AI_GATEWAY_MIGRATION_DB_PASSWORD"] = "test-gw-mig"
        env["AI_GATEWAY_DB_PASSWORD"] = "test-gw-app"
        env["AI_GATEWAY_AUDIT_PURGE_DB_PASSWORD"] = "test-gw-purge"
        env["AI_AGENT_MIGRATION_DB_PASSWORD"] = "test-ag-mig"
        env["AI_AGENT_DB_PASSWORD"] = "test-ag-app"
        env["AI_AGENT_AUDIT_PURGE_DB_PASSWORD"] = "test-ag-purge"
        overrides.forEach { (k, v) -> env[k] = v }

        val process = processBuilder.start()
        val stderr = process.errorStream.bufferedReader().readText()
        assertThat(process.waitFor(SCRIPT_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()

        val count = if (Files.exists(countFile)) Files.readString(countFile).trim().toInt() else 0
        val invocations =
            (1..count).map { idx ->
                PsqlInvocation(
                    args = Files.readString(callsDir.resolve("$idx.args")).trim(),
                    sql = Files.readString(callsDir.resolve("$idx.sql")),
                )
            }
        return ScriptResult(process.exitValue(), stderr, invocations)
    }

    private fun createMockPsql(
        caseDir: Path,
        callsDir: Path,
        countFile: Path,
    ): Path {
        val mockPsql = caseDir.resolve("mock-psql")
        Files.writeString(
            mockPsql,
            """
            #!/usr/bin/env bash
            set -euo pipefail
            n=0
            if [[ -f "${countFile.toAbsolutePath()}" ]]; then
              n=${'$'}(cat "${countFile.toAbsolutePath()}")
            fi
            n=${'$'}((n + 1))
            printf '%s' "${'$'}n" > "${countFile.toAbsolutePath()}"
            printf '%s\n' "${'$'}*" > "${callsDir.toAbsolutePath()}/${'$'}n.args"
            cat > "${callsDir.toAbsolutePath()}/${'$'}n.sql"
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(
            mockPsql,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
        return mockPsql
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

    companion object {
        private const val MAX_IDENTIFIER_BYTES = 63
        private const val OVER_LIMIT_BYTES = 64
        private const val KOREAN_CHARS_FOR_63_BYTES = 21
        private const val KOREAN_CHARS_FOR_66_BYTES = 22
        private const val ASCII_PREFIX_FOR_64_BYTES = 61
        private const val UTF8_66_BYTES = 66
        private const val EXPECTED_PSQL_CALLS = 5
        private const val SCRIPT_TIMEOUT_SECONDS = 30L
    }
}
