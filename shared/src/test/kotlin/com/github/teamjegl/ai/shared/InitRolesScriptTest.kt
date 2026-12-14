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

    private data class ScriptResult(
        val exitCode: Int,
        val stderr: String,
        val psqlCalls: Int,
    )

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

    private fun runInitRoles(overrides: Map<String, String>): ScriptResult {
        val caseDir = Files.createTempDirectory(tempDir, "case")
        val callsFile = caseDir.resolve("calls.log")
        val mockPsql = caseDir.resolve("mock-psql")
        Files.writeString(
            mockPsql,
            """
            #!/usr/bin/env bash
            set -euo pipefail
            echo "CALL" >> "${callsFile.toAbsolutePath()}"
            cat >/dev/null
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

        val script = locateInitRolesScript()
        val processBuilder =
            ProcessBuilder("bash", script.toAbsolutePath().toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val env = processBuilder.environment()
        listOf(
            "AI_GATEWAY_MIGRATION_DB_USER",
            "AI_GATEWAY_DB_USER",
            "AI_GATEWAY_AUDIT_PURGE_DB_USER",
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

        val calls = if (Files.exists(callsFile)) Files.readAllLines(callsFile).size else 0
        return ScriptResult(process.exitValue(), stderr, calls)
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
        private const val EXPECTED_PSQL_CALLS = 4
        private const val SCRIPT_TIMEOUT_SECONDS = 30L
    }
}
