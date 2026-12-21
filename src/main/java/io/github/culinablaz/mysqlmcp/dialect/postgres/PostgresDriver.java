package io.github.culinablaz.mysqlmcp.dialect.postgres;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.dialect.DialectDriver;
import io.github.culinablaz.mysqlmcp.dialect.ServerDialect;
import io.github.culinablaz.mysqlmcp.dialect.ServerIdentity;
import io.github.culinablaz.mysqlmcp.dialect.ServerVersion;
import io.github.culinablaz.mysqlmcp.dialect.postgres.sql.PostgresEngine;
import io.github.culinablaz.mysqlmcp.sql.SqlPolicy;

/**
 * PostgreSQL, through PgJDBC. {@link PostgresEngine} (a PostgreSQL-faithful lexer, JSqlParser and a deny-list of
 * functions with side effects) is its safety engine.
 *
 * <p>Connections are read-only for now: {@link #unsupported} refuses a profile that asks for writes, DDL or
 * masked columns, which come with the write path.
 *
 * <p>A profile's {@code database} is the database to connect to, and its {@code schemas} are PostgreSQL schemas.
 * Unqualified names are in the first of them, or {@code public}; the session reset pins {@code search_path} there.
 */
public final class PostgresDriver implements DialectDriver {

    /** Thread-safe and costly to build, so one for every profile of this type. */
    private static final PostgresEngine ENGINE = new PostgresEngine();

    /** SQLSTATE query_canceled: {@code statement_timeout} or the JDBC query timeout. */
    static final String QUERY_CANCELED = "57014";

    @Override
    public String type() {
        return "postgres";
    }

    @Override
    public Set<String> aliases() {
        return Set.of("postgresql");
    }

    @Override
    public int defaultPort() {
        return 5432;
    }

    /** {@code jdbc:postgresql://host:port/database}, with no URL parameters. */
    @Override
    public String jdbcUrl(ConnectionProfile profile, int port) {
        String host = profile.host().indexOf(':') >= 0 && !profile.host().startsWith("[")
                ? "[" + profile.host() + "]"
                : profile.host();
        String database = URLEncoder.encode(profile.database(), StandardCharsets.UTF_8).replace("+", "%20");
        return "jdbc:postgresql://" + host + ":" + port + "/" + database;
    }

    @Override
    public String jdbcDriverClass() {
        return "org.postgresql.Driver";
    }

    /** PgJDBC settings applied to every connection, whatever the profile says. */
    @Override
    public Map<String, String> forcedProperties(ConnectionProfile profile) {
        Map<String, String> p = new LinkedHashMap<>();
        // PgJDBC runs several ;-separated statements in one call in every query mode; the lexer refuses a ';'
        // inside a statement, which is what keeps it to one.
        p.put("preferQueryMode", "extended");
        // Server messages leave out their DETAIL line, which quotes row values (a duplicate key's value).
        p.put("logServerErrorDetail", "false");
        p.put("logUnclosedConnections", "false");
        p.put("autosave", "never");
        // No Kerberos: GSSAPI needs a JDK module the bundles leave out, and a password login does not use it.
        p.put("gssEncMode", "disable");
        p.put("sslmode", switch (profile.sslMode()) {
            case DISABLED -> "disable";
            case PREFERRED -> "prefer";
            case REQUIRED -> "require";
            case VERIFY_CA -> "verify-ca";
            case VERIFY_IDENTITY -> "verify-full";
        });
        p.put("connectTimeout", String.valueOf(profile.connectTimeoutSeconds()));
        // The JDBC query timeout and statement_timeout end long queries; this only catches a dead network.
        p.put("socketTimeout", String.valueOf(profile.limits().longestQuerySeconds() + 60));
        p.put("tcpKeepAlive", "true");
        p.put("ApplicationName", "mysql-mcp-server");
        return p;
    }

    @Override
    public boolean databaseIsSchema() {
        return false;
    }

    @Override
    public String unsupported(ConnectionProfile profile) {
        if (profile.database() == null) {
            return "a postgres connection needs database: the database to connect to";
        }
        if (profile.access() != AccessLevel.READ_ONLY) {
            return "postgres connections are read-only for now; set access: read-only";
        }
        if (!profile.maskColumns().isEmpty()) {
            return "maskColumns is not supported on postgres connections yet";
        }
        return null;
    }

    @Override
    public Connection connect(String url, Properties properties) throws SQLException {
        Connection c = new org.postgresql.Driver().connect(url, properties);
        if (c == null) {
            throw new SQLException("the PostgreSQL driver did not accept the connection URL");
        }
        return c;
    }

    @Override
    public ServerIdentity identify(Connection connection) throws SQLException {
        String version;
        try (Statement s = connection.createStatement();
                ResultSet rs = s.executeQuery("SELECT current_setting('server_version')")) {
            version = rs.next() ? rs.getString(1) : null;
        }
        return identity(version);
    }

    /** {@code server_version} reads like {@code 18.1 (Debian 18.1-1.pgdg13+1)} or {@code 15.10}. */
    static ServerIdentity identity(String version) {
        String text = version == null ? "" : version;
        return new ServerIdentity(PostgresQuirk.POSTGRES, ServerVersion.parse(text), text);
    }

    @Override
    public ServerDialect attach(ServerIdentity server) {
        return new PostgresDialect(server, PostgresQuirk.TABLE.lookup(server));
    }

    @Override
    public SqlPolicy policy(ConnectionProfile profile) {
        return new SqlPolicy(ENGINE, profile, defaultSchema(profile));
    }

    /** The schema unqualified names are in: the first of the profile's {@code schemas}, or {@code public}. */
    static String defaultSchema(ConnectionProfile profile) {
        return profile.schemas().isEmpty() ? "public" : profile.schemas().get(0);
    }

    @Override
    public boolean isTimeout(SQLException e) {
        return QUERY_CANCELED.equals(e.getSQLState());
    }

    @Override
    public String knownError(SQLException e, ConnectionProfile profile) {
        String state = e.getSQLState();
        if (state == null) {
            return null;
        }
        return switch (state) {
            case "28P01", "28000" -> "Access denied: PostgreSQL rejected the account configured for connection '"
                    + profile.name() + "'. Check its user and password in the server config.";
            case "25006" -> "The statement tried to write, and connection '" + profile.name() + "' runs every "
                    + "read in a read-only transaction.";
            default -> null;
        };
    }

    @Override
    public String loginProblem(SQLException e) {
        String state = e.getSQLState();
        if (state == null) {
            return null;
        }
        return switch (state) {
            case "28P01", "28000" -> "access denied";
            case "3D000" -> "unknown database";
            default -> null;
        };
    }
}
