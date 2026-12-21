package io.github.culinablaz.mysqlmcp.dialect.mysql;

import static io.github.culinablaz.mysqlmcp.dialect.mysql.MySqlQuirk.ANALYZE_STATEMENT;
import static io.github.culinablaz.mysqlmcp.dialect.mysql.MySqlQuirk.EXECUTION_TIME_MILLIS;
import static io.github.culinablaz.mysqlmcp.dialect.mysql.MySqlQuirk.EXPLAIN_ANALYZE;
import static io.github.culinablaz.mysqlmcp.dialect.mysql.MySqlQuirk.EXPLAIN_TREE;
import static io.github.culinablaz.mysqlmcp.dialect.mysql.MySqlQuirk.INDEX_EXPRESSIONS;
import static io.github.culinablaz.mysqlmcp.dialect.mysql.MySqlQuirk.ROLES_NEED_USING;
import static io.github.culinablaz.mysqlmcp.dialect.mysql.MySqlQuirk.STATEMENT_TIME_SECONDS;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.mysqlmcp.config.Limits;
import io.github.culinablaz.mysqlmcp.dialect.Explain;
import io.github.culinablaz.mysqlmcp.dialect.GrantReport;
import io.github.culinablaz.mysqlmcp.dialect.ServerDialect;
import io.github.culinablaz.mysqlmcp.dialect.ServerIdentity;

/** A MySQL or MariaDB server, with the flags {@link MySqlQuirk#TABLE} sets for its version. */
final class MySqlDialect implements ServerDialect {

    private static final Logger LOG = LoggerFactory.getLogger(MySqlDialect.class);

    private static final Set<String> SYSTEM_SCHEMAS = Set.of("mysql", "sys", "information_schema",
            "performance_schema");

    private final ServerIdentity identity;
    private final Set<MySqlQuirk> quirks;

    MySqlDialect(ServerIdentity identity, Set<MySqlQuirk> quirks) {
        this.identity = identity;
        this.quirks = Set.copyOf(quirks);
    }

    Set<MySqlQuirk> quirks() {
        return quirks;
    }

    @Override
    public ServerIdentity identity() {
        return identity;
    }

    @Override
    public String productName() {
        return identity.product().equals(MySqlQuirk.MARIADB) ? "MariaDB" : "MySQL";
    }

    @Override
    public void resetSession(Connection connection, Limits limits, boolean readOnly) throws SQLException {
        SessionGuard.apply(connection, limits, readOnly, timeLimitAssignment(limits.queryTimeoutSeconds()));
    }

    /**
     * The session assignment that limits statement run time: {@code max_execution_time} in milliseconds on
     * MySQL (SELECT only), {@code max_statement_time} in seconds on MariaDB (every statement), or {@code null}
     * on a server with neither.
     */
    String timeLimitAssignment(int seconds) {
        if (quirks.contains(STATEMENT_TIME_SECONDS)) {
            return "max_statement_time = " + seconds;
        }
        if (quirks.contains(EXECUTION_TIME_MILLIS)) {
            return "max_execution_time = " + (seconds * 1000L);
        }
        return null;
    }

    @Override
    public GrantReport grants(Connection connection) throws SQLException {
        return GrantChecker.check(connection, quirks.contains(ROLES_NEED_USING));
    }

    @Override
    public List<String> userSchemas(Connection connection) throws SQLException {
        List<String> schemas = new ArrayList<>();
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery("SHOW DATABASES")) {
            while (rs.next()) {
                String name = rs.getString(1);
                if (!SYSTEM_SCHEMAS.contains(name.toLowerCase(Locale.ROOT))) {
                    schemas.add(name);
                }
            }
        }
        return schemas;
    }

    /**
     * Both servers list in {@code information_schema.ROUTINES} only the routines the account may run or alter,
     * and resolve a bare name in the default schema only. Loadable functions (UDFs) are server-wide and listed
     * in {@code mysql.func}, which an agent's account normally cannot read: then they are left out, and the
     * deny-list of {@code StatementClassifier} and the grants are what covers them. Covered by
     * {@code ReadPathIT.storedFunctionsAreRefusedWhereReachIsLimited}.
     */
    @Override
    public Set<String> storedFunctions(Connection connection) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement s = connection.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT ROUTINE_NAME FROM information_schema.ROUTINES "
                    + "WHERE ROUTINE_TYPE = 'FUNCTION' AND ROUTINE_SCHEMA = DATABASE()")) {
                while (rs.next()) {
                    names.add(rs.getString(1).toLowerCase(Locale.ROOT));
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT name FROM mysql.func")) {
                while (rs.next()) {
                    names.add(rs.getString(1).toLowerCase(Locale.ROOT));
                }
            } catch (SQLException e) {
                LOG.debug("The account cannot list loadable functions: {}", e.getMessage());
            }
        }
        return Set.copyOf(names);
    }

    /**
     * MySQL: {@code EXPLAIN FORMAT=TREE|JSON} and {@code EXPLAIN ANALYZE} (tree only). MariaDB has no tree
     * format and spells the analyzing form {@code ANALYZE [FORMAT=JSON]}. Without a tree format the plan comes
     * back as the traditional table.
     */
    @Override
    public Explain explain(String format, boolean analyze, String sql) {
        boolean json = format.equals("json");
        if (quirks.contains(ANALYZE_STATEMENT)) {
            return new Explain((analyze ? "ANALYZE " : "EXPLAIN ") + (json ? "FORMAT=JSON " : "") + sql,
                    json ? "json" : "traditional");
        }
        if (analyze) {
            if (!quirks.contains(EXPLAIN_ANALYZE)) {
                throw new IllegalArgumentException(productName() + " " + identity.version()
                        + " has no EXPLAIN ANALYZE (it came in MySQL 8.0.18).");
            }
            if (json) {
                throw new IllegalArgumentException("On MySQL, analyze only works with format tree.");
            }
            return new Explain("EXPLAIN ANALYZE " + sql, "tree");
        }
        if (json) {
            return new Explain("EXPLAIN FORMAT=JSON " + sql, "json");
        }
        return quirks.contains(EXPLAIN_TREE) ? new Explain("EXPLAIN FORMAT=TREE " + sql, "tree")
                : new Explain("EXPLAIN " + sql, "traditional");
    }

    /** MySQL 8.0.13+ stores functional index parts in {@code EXPRESSION}; MariaDB has no such column. */
    @Override
    public String indexColumnExpression() {
        return quirks.contains(INDEX_EXPRESSIONS) ? "COALESCE(COLUMN_NAME, CONCAT('(', EXPRESSION, ')'))"
                : "COLUMN_NAME";
    }
}
