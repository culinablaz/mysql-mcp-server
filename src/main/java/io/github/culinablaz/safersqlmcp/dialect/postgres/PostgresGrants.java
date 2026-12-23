package io.github.culinablaz.safersqlmcp.dialect.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.TreeSet;

import io.github.culinablaz.safersqlmcp.dialect.GrantReport;

/**
 * What the account may do on a PostgreSQL server, sorted as {@link GrantReport} wants. Covered by
 * {@code PostgresReadIT.grantsAreSorted}.
 *
 * <ul>
 *   <li>write: INSERT, UPDATE, DELETE or TRUNCATE on any table, owning one (an owner can alter or drop it),
 *       CREATE on a schema or on the database, and the {@code pg_write_all_data} role;</li>
 *   <li>extra: REFERENCES and TRIGGER on tables, and {@code pg_monitor} (TEMPORARY on the database is left out:
 *       every account has it by default, and the policy refuses CREATE);</li>
 *   <li>risky: superuser, CREATEROLE, CREATEDB, REPLICATION, BYPASSRLS, and the roles that reach the server's files,
 *       programs or other sessions.</li>
 * </ul>
 */
final class PostgresGrants {

    private static final String TABLES = "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n "
            + "ON n.oid = c.relnamespace WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f') "
            + "AND n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg\\_toast%'";

    private static final String PRIVILEGES = "SELECT p.priv FROM (VALUES ('INSERT'), ('UPDATE'), ('DELETE'), "
            + "('TRUNCATE'), ('REFERENCES'), ('TRIGGER')) AS p(priv) WHERE EXISTS (SELECT 1 " + TABLES
            + " AND has_table_privilege(c.oid, p.priv)) "
            + "UNION ALL SELECT 'OWNER' WHERE EXISTS (SELECT 1 " + TABLES + " AND pg_has_role(c.relowner, 'USAGE')) "
            + "UNION ALL SELECT 'CREATE' WHERE EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n "
            + "WHERE n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema' "
            + "AND has_schema_privilege(n.oid, 'CREATE')) "
            + "OR has_database_privilege(current_database(), 'CREATE')";

    private static final String ATTRIBUTES = "SELECT rolsuper, rolcreaterole, rolcreatedb, rolreplication, "
            + "rolbypassrls FROM pg_catalog.pg_roles WHERE rolname = current_user";

    private static final String ROLES = "SELECT rolname FROM pg_catalog.pg_roles WHERE rolname IN "
            + "('pg_read_server_files', 'pg_write_server_files', 'pg_execute_server_program', 'pg_signal_backend', "
            + "'pg_write_all_data', 'pg_monitor', 'pg_signal_autovacuum_worker', 'pg_create_subscription', "
            + "'pg_checkpoint') AND pg_has_role(current_user, oid, 'MEMBER')";

    private static final Set<String> RISKY_ROLES = Set.of("pg_read_server_files", "pg_write_server_files",
            "pg_execute_server_program", "pg_signal_backend", "pg_signal_autovacuum_worker", "pg_create_subscription",
            "pg_checkpoint");

    private PostgresGrants() {
    }

    static GrantReport check(Connection connection) throws SQLException {
        Set<String> write = new TreeSet<>();
        Set<String> extra = new TreeSet<>();
        Set<String> risky = new TreeSet<>();
        try (Statement s = connection.createStatement()) {
            try (ResultSet rs = s.executeQuery(PRIVILEGES)) {
                while (rs.next()) {
                    String p = rs.getString(1);
                    switch (p) {
                        case "REFERENCES", "TRIGGER" -> extra.add(p);
                        default -> write.add(p);
                    }
                }
            }
            try (ResultSet rs = s.executeQuery(ATTRIBUTES)) {
                if (rs.next()) {
                    attribute(rs, "rolsuper", "SUPERUSER", risky, write);
                    attribute(rs, "rolcreaterole", "CREATEROLE", risky, write);
                    attribute(rs, "rolcreatedb", "CREATEDB", risky, write);
                    attribute(rs, "rolreplication", "REPLICATION", risky, null);
                    attribute(rs, "rolbypassrls", "BYPASSRLS", risky, null);
                }
            }
            try (ResultSet rs = s.executeQuery(ROLES)) {
                while (rs.next()) {
                    String role = rs.getString(1);
                    if (RISKY_ROLES.contains(role)) {
                        risky.add(role);
                    } else if (role.equals("pg_write_all_data")) {
                        write.add(role);
                    } else {
                        extra.add(role);
                    }
                }
            }
        }
        extra.addAll(risky);
        return new GrantReport(write, extra, risky);
    }

    private static void attribute(ResultSet rs, String column, String name, Set<String> risky, Set<String> write)
            throws SQLException {
        if (rs.getBoolean(column)) {
            risky.add(name);
            if (write != null) {
                write.add(name);
            }
        }
    }
}
