package com.github.teamjegl.ai.shared

import org.testcontainers.postgresql.PostgreSQLContainer
import java.security.SecureRandom
import java.sql.DriverManager
import java.sql.Statement
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Three separated non-superuser DB logins mirroring production role isolation. */
data class ServiceDbAccounts(
    val url: String,
    val migratorUser: String,
    val migratorPassword: String,
    val appUser: String,
    val appPassword: String,
    val purgerUser: String,
    val purgerPassword: String,
)

/** One PostgreSQL container per test JVM, shared by every test class (one Test Guard set). */
object TestDatabase {
    private const val AGENT_PREFIX = "ai_agent"

    private val container: PostgreSQLContainer? =
        if (System.getenv("AI_TEST_JDBC_URL") == null) PostgreSQLContainer("postgres:18.7").apply { start() } else null
    private val random = SecureRandom()
    private val provisioned = ConcurrentHashMap<String, ServiceDbAccounts>()

    val url: String get() = container?.jdbcUrl ?: requireNotNull(System.getenv("AI_TEST_JDBC_URL"))
    val user: String get() = container?.username ?: requireNotNull(System.getenv("AI_TEST_JDBC_USER"))
    val password: String get() = container?.password ?: System.getenv("AI_TEST_JDBC_PASSWORD").orEmpty()

    /**
     * Pre-provisions the NOLOGIN functional roles (`<prefix>_app`, `<prefix>_audit_purger`) and three
     * separate non-superuser LOGIN accounts (migrator owner, least-privilege app login, audit purger login)
     * using ephemeral per-JVM random passwords.
     */
    fun provisionServiceAccounts(prefix: String): ServiceDbAccounts =
        provisioned.computeIfAbsent(prefix) {
            require(prefix.matches(Regex("[a-z][a-z0-9_]{1,30}"))) { "Invalid DB prefix: $prefix" }
            val accounts =
                ServiceDbAccounts(
                    url = url,
                    migratorUser = "${prefix}_migrator",
                    migratorPassword = ephemeralPassword(),
                    appUser = "${prefix}_app_login",
                    appPassword = ephemeralPassword(),
                    purgerUser = "${prefix}_audit_purger_login",
                    purgerPassword = ephemeralPassword(),
                )
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { stmt ->
                    createFunctionalRoles(stmt, "${prefix}_app", "${prefix}_audit_purger")
                    createLoginRoles(stmt, accounts)
                    grantServicePrivileges(stmt, "${prefix}_app", "${prefix}_audit_purger", accounts)
                    if (prefix == AGENT_PREFIX) {
                        provisionAgentRoles(stmt, accounts)
                    }
                }
            }
            accounts
        }

    /**
     * Provisions or reconciles the agent-only NOLOGIN functional roles (`r19_editor`, `r19_workflow`,
     * `r19_runtime`, `r19_auditor`) and their memberships on the given agent service accounts.
     * Does not alter database/schema ownership or login passwords.
     */
    fun provisionAgentRoles(accounts: ServiceDbAccounts) {
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { stmt ->
                provisionAgentRoles(stmt, accounts)
            }
        }
    }

    private fun createFunctionalRoles(
        stmt: Statement,
        appRole: String,
        purgerRole: String,
    ) {
        stmt.execute(
            """
            DO ${'$'}${'$'}
            BEGIN
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$appRole') THEN
                    CREATE ROLE $appRole NOLOGIN;
                END IF;
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$purgerRole') THEN
                    CREATE ROLE $purgerRole NOLOGIN;
                END IF;
            END
            ${'$'}${'$'};
            """.trimIndent(),
        )
    }

    private fun createLoginRoles(
        stmt: Statement,
        accounts: ServiceDbAccounts,
    ) {
        upsertLoginRole(stmt, accounts.migratorUser, accounts.migratorPassword, inherit = false)
        upsertLoginRole(stmt, accounts.appUser, accounts.appPassword, inherit = true)
        upsertLoginRole(stmt, accounts.purgerUser, accounts.purgerPassword, inherit = true)
    }

    private fun upsertLoginRole(
        stmt: Statement,
        role: String,
        rolePassword: String,
        inherit: Boolean,
    ) {
        val inheritOption = if (inherit) "INHERIT" else "NOINHERIT"
        stmt.execute(
            """
            DO ${'$'}${'$'}
            BEGIN
                IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$role') THEN
                    CREATE ROLE $role LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE $inheritOption
                        PASSWORD '$rolePassword';
                ELSE
                    ALTER ROLE $role LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE $inheritOption
                        PASSWORD '$rolePassword';
                END IF;
            END
            ${'$'}${'$'};
            """.trimIndent(),
        )
    }

    private fun grantServicePrivileges(
        stmt: Statement,
        appRole: String,
        purgerRole: String,
        accounts: ServiceDbAccounts,
    ) {
        stmt.execute("GRANT $appRole TO ${accounts.appUser}")
        stmt.execute("GRANT $purgerRole TO ${accounts.purgerUser}")
        stmt.execute("REVOKE $purgerRole FROM ${accounts.appUser}")
        stmt.execute("REVOKE $appRole FROM ${accounts.purgerUser}")
        stmt.execute("ALTER SCHEMA public OWNER TO ${accounts.migratorUser}")
        stmt.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
        stmt.execute("GRANT USAGE ON SCHEMA public TO $appRole, $purgerRole")
        stmt.execute(
            """
            DO ${'$'}${'$'}
            BEGIN
                EXECUTE format(
                    'GRANT CONNECT ON DATABASE %I TO %I, %I, %I',
                    current_database(), '${accounts.migratorUser}', '${accounts.appUser}', '${accounts.purgerUser}'
                );
            END
            ${'$'}${'$'};
            """.trimIndent(),
        )
    }

    private fun provisionAgentRoles(
        stmt: Statement,
        accounts: ServiceDbAccounts,
    ) = AgentRoleProvisioner.apply(stmt, accounts)

    private fun ephemeralPassword(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

private object AgentRoleProvisioner {
    fun apply(
        stmt: Statement,
        accounts: ServiceDbAccounts,
    ) {
        upsertFunctionalRoles(stmt)
        revokeDisallowedMemberships(stmt, accounts)
        stmt.execute("GRANT r19_workflow TO ${accounts.migratorUser} WITH ADMIN TRUE, INHERIT FALSE, SET FALSE")
        stmt.execute("GRANT r19_runtime TO ${accounts.appUser} WITH ADMIN FALSE, INHERIT TRUE, SET FALSE")
        stmt.execute(
            """
            DO ${'$'}${'$'}
            BEGIN
                EXECUTE format(
                    'GRANT CONNECT ON DATABASE %I TO r19_editor, r19_workflow, r19_auditor',
                    current_database()
                );
                EXECUTE format(
                    'REVOKE CONNECT ON DATABASE %I FROM r19_runtime',
                    current_database()
                );
            END
            ${'$'}${'$'};
            """.trimIndent(),
        )
        stmt.execute("GRANT USAGE ON SCHEMA public TO r19_editor, r19_workflow, r19_runtime, r19_auditor")
        verify(stmt, accounts)
    }

    private fun upsertFunctionalRoles(stmt: Statement) {
        stmt.execute(
            """
            DO ${'$'}${'$'}
            DECLARE
                role_name text;
            BEGIN
                FOREACH role_name IN ARRAY ARRAY['r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor'] LOOP
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = role_name) THEN
                        EXECUTE format('CREATE ROLE %I NOLOGIN', role_name);
                    END IF;
                    EXECUTE format(
                        'ALTER ROLE %I NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS',
                        role_name
                    );
                END LOOP;
            END
            ${'$'}${'$'};
            """.trimIndent(),
        )
    }

    private fun revokeDisallowedMemberships(
        stmt: Statement,
        accounts: ServiceDbAccounts,
    ) {
        stmt.execute(
            """
            DO ${'$'}${'$'}
            DECLARE
                rec record;
            BEGIN
                FOR rec IN
                    SELECT r.rolname AS role_name, m.rolname AS member_name, g.rolname AS grantor_name
                    FROM pg_auth_members am
                    JOIN pg_roles r ON r.oid = am.roleid
                    JOIN pg_roles m ON m.oid = am.member
                    JOIN pg_roles g ON g.oid = am.grantor
                    WHERE (m.rolname = '${accounts.appUser}'
                           AND r.rolname IN ('r19_editor', 'r19_workflow', 'r19_auditor'))
                       OR (m.rolname = '${accounts.purgerUser}'
                           AND r.rolname IN ('r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor'))
                       OR (m.rolname = '${accounts.migratorUser}'
                           AND r.rolname IN ('r19_editor', 'r19_runtime', 'r19_auditor'))
                    ORDER BY m.rolname, r.rolname, g.rolname
                LOOP
                    EXECUTE format(
                        'REVOKE %I FROM %I GRANTED BY %I',
                        rec.role_name,
                        rec.member_name,
                        rec.grantor_name
                    );
                END LOOP;
            END
            ${'$'}${'$'};
            """.trimIndent(),
        )
    }

    private fun verify(
        stmt: Statement,
        accounts: ServiceDbAccounts,
    ) {
        stmt.execute(
            """
            DO ${'$'}${'$'}
            DECLARE
                rec record;
            BEGIN
                FOR rec IN
                    SELECT m.rolname AS member_name, r.rolname AS role_name
                    FROM (
                        SELECT '${accounts.appUser}'::text AS member_name, r.role_name
                        FROM unnest(ARRAY['r19_editor', 'r19_workflow', 'r19_auditor']) AS r(role_name)
                        UNION ALL
                        SELECT '${accounts.purgerUser}'::text AS member_name, r.role_name
                        FROM unnest(ARRAY['r19_editor', 'r19_workflow', 'r19_runtime', 'r19_auditor']) AS r(role_name)
                        UNION ALL
                        SELECT '${accounts.migratorUser}'::text AS member_name, r.role_name
                        FROM unnest(ARRAY['r19_editor', 'r19_runtime', 'r19_auditor']) AS r(role_name)
                    ) expected
                    JOIN pg_roles m ON m.rolname = expected.member_name
                    JOIN pg_roles r ON r.rolname = expected.role_name
                    WHERE pg_has_role(m.oid, r.oid, 'MEMBER')
                LOOP
                    RAISE EXCEPTION 'Disallowed role membership remains: % is a member of %',
                        rec.member_name, rec.role_name;
                END LOOP;

                IF NOT EXISTS (
                    SELECT 1
                    FROM pg_roles m
                    WHERE m.rolname = '${accounts.migratorUser}'
                      AND pg_has_role(m.oid, 'r19_workflow', 'MEMBER WITH ADMIN OPTION')
                ) THEN
                    RAISE EXCEPTION 'Migration account lacks ADMIN OPTION on r19_workflow: %',
                        '${accounts.migratorUser}';
                END IF;
            END
            ${'$'}${'$'};
            """.trimIndent(),
        )
    }
}
