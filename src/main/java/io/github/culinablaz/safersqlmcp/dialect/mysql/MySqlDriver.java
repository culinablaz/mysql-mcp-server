package io.github.culinablaz.safersqlmcp.dialect.mysql;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.dialect.DialectDriver;
import io.github.culinablaz.safersqlmcp.dialect.ServerDialect;
import io.github.culinablaz.safersqlmcp.dialect.ServerIdentity;
import io.github.culinablaz.safersqlmcp.dialect.ServerVersion;
import io.github.culinablaz.safersqlmcp.dialect.mysql.sql.MySqlEngine;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;

/**
 * MySQL and MariaDB, through Connector/J. The {@code dialect.mysql.sql} package (MySQL-faithful lexer,
 * classifier, masks) is this driver's safety engine, {@link MySqlEngine}.
 */
public final class MySqlDriver implements DialectDriver {

    /** Thread-safe and costly to build, so one for every profile of this type. */
    private static final MySqlEngine ENGINE = new MySqlEngine();

    @Override
    public String type() {
        return "mysql";
    }

    @Override
    public Set<String> aliases() {
        return Set.of("mariadb");
    }

    @Override
    public int defaultPort() {
        return 3306;
    }

    /** {@code jdbc:mysql://host:port/database}, with no URL parameters. */
    @Override
    public String jdbcUrl(ConnectionProfile profile, int port) {
        String host = profile.host().indexOf(':') >= 0 && !profile.host().startsWith("[")
                ? "[" + profile.host() + "]"
                : profile.host();
        String database = profile.database() == null ? ""
                : URLEncoder.encode(profile.database(), StandardCharsets.UTF_8).replace("+", "%20");
        return "jdbc:mysql://" + host + ":" + port + "/" + database;
    }

    @Override
    public String jdbcDriverClass() {
        return "com.mysql.cj.jdbc.Driver";
    }

    /** Connector/J settings applied to every connection, whatever the profile says. */
    @Override
    public Map<String, String> forcedProperties(ConnectionProfile profile) {
        Map<String, String> p = new LinkedHashMap<>();
        // One statement per call, and no client-side file access. These are Connector/J's defaults,
        // set explicitly so a later default change or a URL edit cannot turn them on.
        p.put("allowMultiQueries", "false");
        p.put("allowLoadLocalInfile", "false");
        p.put("allowUrlInLocalInfile", "false");
        p.put("autoDeserialize", "false");
        // SessionGuard sends SET SESSION TRANSACTION READ ONLY/WRITE itself on every borrow (the driver
        // skips it on MariaDB 10.x), so the driver's own copy would only be a duplicate round trip.
        p.put("readOnlyPropagatesToServer", "false");
        p.put("sslMode", profile.sslMode().name());
        p.put("allowPublicKeyRetrieval", String.valueOf(profile.allowPublicKeyRetrieval()));
        p.put("characterEncoding", "UTF-8");
        p.put("connectTimeout", String.valueOf(profile.connectTimeoutSeconds() * 1000));
        // The JDBC query timeout ends long queries; this only catches a dead network.
        p.put("socketTimeout", String.valueOf((profile.limits().longestQuerySeconds() + 60) * 1000));
        p.put("tcpKeepAlive", "true");
        // Report TINYINT(1) and YEAR as the numbers they are.
        p.put("tinyInt1isBit", "false");
        p.put("yearIsDateType", "false");
        p.put("useServerPrepStmts", "false");
        p.put("logger", "Slf4JLogger");
        p.put("connectionAttributes", "program_name:safer-sql-mcp");
        return p;
    }

    @Override
    public Connection connect(String url, Properties properties) throws SQLException {
        Connection c = new com.mysql.cj.jdbc.Driver().connect(url, properties);
        if (c == null) {
            throw new SQLException("the MySQL driver did not accept the connection URL");
        }
        return c;
    }

    @Override
    public ServerIdentity identify(Connection connection) throws SQLException {
        String version;
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery("SELECT VERSION()")) {
            version = rs.next() ? rs.getString(1) : null;
        }
        return identity(version);
    }

    /**
     * MariaDB versions contain {@code MariaDB}, as in {@code 11.4.14-MariaDB-ubu2404}. Older MariaDB servers put
     * {@code 5.5.5-} in front for replication clients, which is not their version.
     */
    static ServerIdentity identity(String version) {
        String text = version == null ? "" : version;
        boolean mariadb = text.toLowerCase(Locale.ROOT).contains("mariadb");
        String numbers = mariadb && text.startsWith("5.5.5-") ? text.substring("5.5.5-".length()) : text;
        return new ServerIdentity(mariadb ? MySqlQuirk.MARIADB : MySqlQuirk.MYSQL, ServerVersion.parse(numbers),
                text);
    }

    @Override
    public ServerDialect attach(ServerIdentity server) {
        return new MySqlDialect(server, MySqlQuirk.TABLE.lookup(server));
    }

    @Override
    public SqlPolicy policy(ConnectionProfile profile) {
        return new SqlPolicy(ENGINE, profile);
    }

    @Override
    public boolean isTimeout(SQLException e) {
        int code = e.getErrorCode();
        return e instanceof SQLTimeoutException || code == 3024 || code == 1969; // 1969: MariaDB max_statement_time
    }

    @Override
    public String knownError(SQLException e, ConnectionProfile profile) {
        return switch (e.getErrorCode()) {
            case 1175 -> "sql_safe_updates refused an UPDATE or DELETE whose WHERE clause does not use a key column. "
                    + "Add a WHERE condition on a key column, or a LIMIT.";
            case 1045 -> "Access denied: MySQL rejected the account configured for connection '" + profile.name()
                    + "'. Check its user and password in the server config.";
            // The server's message names only collations and the operation. 1267: two, 1270: three, 1271: more.
            case 1267, 1270, 1271 -> e.getMessage() + ". The compared or combined texts have different collations. Name "
                    + "one collation in the statement, such as a.code = b.code COLLATE utf8mb4_unicode_ci, or "
                    + "CONVERT(b.code USING utf8mb4) COLLATE utf8mb4_unicode_ci if the character sets differ too. The "
                    + "side with COLLATE may not use its index. describe_table shows the collations.";
            default -> null;
        };
    }

    @Override
    public String loginProblem(SQLException e) {
        return switch (e.getErrorCode()) {
            case 1045 -> "access denied";
            case 1049 -> "unknown database";
            default -> null;
        };
    }
}
