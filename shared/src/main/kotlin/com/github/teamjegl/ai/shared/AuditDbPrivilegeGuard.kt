package com.github.teamjegl.ai.shared

import javax.sql.DataSource

/**
 * Verifies at startup that the application's runtime DB login is neither a superuser, nor the owner
 * (or member of the owner) of the append-only audit table, nor a member of the dedicated purge role,
 * and holds no UPDATE/DELETE/TRUNCATE privileges on the audit table.
 */
object AuditDbPrivilegeGuard {
    fun verify(
        dataSource: DataSource,
        auditTable: String,
        purgerRole: String,
    ) {
        dataSource.connection.use { connection ->
            val snapshot = querySnapshot(connection, auditTable, purgerRole)
            val violations = collectViolations(snapshot, auditTable, purgerRole)
            if (violations.isNotEmpty()) {
                error(
                    "Unsafe DB privileges for runtime role '${snapshot.currentRole}' on audit table " +
                        "'$auditTable' (owner='${snapshot.tableOwner}'): ${violations.joinToString("; ")}",
                )
            }
        }
    }

    private fun querySnapshot(
        connection: java.sql.Connection,
        auditTable: String,
        purgerRole: String,
    ): PrivilegeSnapshot {
        val sql =
            """
            SELECT
                current_user AS current_role,
                COALESCE((SELECT rolsuper FROM pg_roles WHERE rolname = current_user), false) AS is_superuser,
                t.tableowner AS table_owner,
                pg_has_role(current_user, t.tableowner, 'MEMBER') AS is_owner_member,
                CASE
                    WHEN EXISTS (SELECT 1 FROM pg_roles WHERE rolname = ?)
                        THEN pg_has_role(current_user, ?, 'MEMBER')
                    ELSE true
                END AS is_purger_member,
                has_table_privilege(current_user, format('%I.%I', t.schemaname, t.tablename), 'INSERT') AS can_insert,
                has_table_privilege(current_user, format('%I.%I', t.schemaname, t.tablename), 'UPDATE') AS can_update,
                has_table_privilege(current_user, format('%I.%I', t.schemaname, t.tablename), 'DELETE') AS can_delete,
                has_table_privilege(current_user, format('%I.%I', t.schemaname, t.tablename), 'TRUNCATE') AS can_truncate
            FROM pg_tables t
            WHERE t.schemaname = current_schema()
              AND t.tablename = ?
            """.trimIndent()
        return connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, purgerRole)
            stmt.setString(2, purgerRole)
            stmt.setString(3, auditTable)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) {
                    error("Audit table '$auditTable' was not found in current schema")
                }
                PrivilegeSnapshot(
                    currentRole = rs.getString("current_role"),
                    isSuperuser = rs.getBoolean("is_superuser"),
                    tableOwner = rs.getString("table_owner"),
                    isOwnerMember = rs.getBoolean("is_owner_member"),
                    isPurgerMember = rs.getBoolean("is_purger_member"),
                    canInsert = rs.getBoolean("can_insert"),
                    canUpdate = rs.getBoolean("can_update"),
                    canDelete = rs.getBoolean("can_delete"),
                    canTruncate = rs.getBoolean("can_truncate"),
                )
            }
        }
    }

    private fun collectViolations(
        snapshot: PrivilegeSnapshot,
        auditTable: String,
        purgerRole: String,
    ): List<String> =
        buildList {
            if (snapshot.isSuperuser) add("role must not be SUPERUSER")
            if (snapshot.currentRole == snapshot.tableOwner || snapshot.isOwnerMember) {
                add("role must not own or inherit owner '${snapshot.tableOwner}' of '$auditTable'")
            }
            if (snapshot.isPurgerMember) {
                add("role must not be a member of purger role '$purgerRole' (or purger role missing)")
            }
            if (snapshot.canUpdate) add("role must not have UPDATE on '$auditTable'")
            if (snapshot.canDelete) add("role must not have DELETE on '$auditTable'")
            if (snapshot.canTruncate) add("role must not have TRUNCATE on '$auditTable'")
            if (!snapshot.canInsert) add("role must have INSERT on '$auditTable'")
        }

    private data class PrivilegeSnapshot(
        val currentRole: String,
        val isSuperuser: Boolean,
        val tableOwner: String,
        val isOwnerMember: Boolean,
        val isPurgerMember: Boolean,
        val canInsert: Boolean,
        val canUpdate: Boolean,
        val canDelete: Boolean,
        val canTruncate: Boolean,
    )
}
