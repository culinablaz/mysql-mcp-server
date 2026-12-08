package io.github.culinablaz.mysqlmcp.ui;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.db.DataSourceFactory;
import io.github.culinablaz.mysqlmcp.db.ErrorMessages;
import io.github.culinablaz.mysqlmcp.db.GrantChecker;
import io.github.culinablaz.mysqlmcp.db.GrantReport;
import io.github.culinablaz.mysqlmcp.db.ServerFlavor;

/** "Test connection" in the UI: connects once and reports version, grants and databases. */
final class ConnectionTester {

    private static final Set<String> SYSTEM_SCHEMAS = Set.of("mysql", "sys", "information_schema",
            "performance_schema");

    private ConnectionTester() {
    }

    static Map<String, Object> test(ConnectionProfile profile, String password) {
        Map<String, Object> out = new LinkedHashMap<>();
        try (Connection c = DataSourceFactory.connectDirectly(profile, password)) {
            String version;
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT VERSION()")) {
                version = rs.next() ? rs.getString(1) : "";
            }
            ServerFlavor flavor = ServerFlavor.fromVersion(version);
            GrantReport grants = GrantChecker.check(c, flavor);
            List<String> schemas = new ArrayList<>();
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SHOW DATABASES")) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (!SYSTEM_SCHEMAS.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                        schemas.add(name);
                    }
                }
            }
            out.put("ok", true);
            out.put("version", version);
            out.put("product", flavor.product());
            out.put("writePrivileges", List.copyOf(grants.writePrivileges()));
            out.put("extraPrivileges", List.copyOf(grants.extraPrivileges()));
            out.put("schemas", schemas);
            out.put("advice", advice(profile, grants));
        } catch (SQLException e) {
            out.put("ok", false);
            out.put("error", ErrorMessages.describe(e, profile));
        }
        return out;
    }

    /** One sentence about whether the account fits the access level chosen. */
    private static String advice(ConnectionProfile profile, GrantReport grants) {
        if (profile.access() == AccessLevel.READ_ONLY && grants.canWrite()) {
            return "This account can also write (" + String.join(", ", grants.writePrivileges()) + "). The server "
                    + "still blocks writes, but an account with only SELECT is safer. Turn on \"Require read-only "
                    + "grants\" to refuse it.";
        }
        if (profile.access() == AccessLevel.READ_ONLY) {
            return "Good: this account can only read.";
        }
        return "Connected. Keep execute_write and execute_ddl on \"ask\" in your editor.";
    }
}
