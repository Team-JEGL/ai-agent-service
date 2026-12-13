package com.github.teamjegl.ai.shared

import org.testcontainers.postgresql.PostgreSQLContainer

/** One PostgreSQL container per test JVM, shared by every test class (one Test Guard set). */
object TestDatabase {
    private val container: PostgreSQLContainer? =
        if (System.getenv("AI_TEST_JDBC_URL") == null) PostgreSQLContainer("postgres:18.7").apply { start() } else null

    val url: String get() = container?.jdbcUrl ?: requireNotNull(System.getenv("AI_TEST_JDBC_URL"))
    val user: String get() = container?.username ?: requireNotNull(System.getenv("AI_TEST_JDBC_USER"))
    val password: String get() = container?.password ?: System.getenv("AI_TEST_JDBC_PASSWORD").orEmpty()
}
