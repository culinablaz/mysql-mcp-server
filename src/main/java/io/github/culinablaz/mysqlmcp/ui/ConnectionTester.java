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
import io.github.culinablaz.mysqlmcp.config.TunnelCommand;
import io.github.culinablaz.mysqlmcp.db.DataSourceFactory;
import io.github.culinablaz.mysqlmcp.db.ErrorMessages;
import io.github.culinablaz.mysqlmcp.db.GrantChecker;
import io.github.culinablaz.mysqlmcp.db.GrantReport;
import io.github.culinablaz.mysqlmcp.db.ServerFlavor;
import io.github.culinablaz.mysqlmcp.db.Tunnel;

/** "Test connection" in the UI: connects once and reports version, grants and databases. */
final class ConnectionTester {

    private static final Set<String> SYSTEM_SCHEMAS = Set.of("mysql", "sys", "information_schema",
            "performance_schema");
    private static final java.time.Duration TUNNEL_START = java.time.Duration.ofSeconds(30);

    private ConnectionTester() {
    }

    static Map<String, Object> test(ConnectionProfile profile, String password) {
        if (!profile.hasTunnel()) {
            return test(profile, password, profile.port());
        }
        // A tunnel of its own, stopped afterwards: the server's tunnel may not be running, and the
        // command being tested may not be saved yet.
        try (Tunnel tunnel = new Tunnel(profile.name(), TunnelCommand.parse(profile.tunnel()), Tunnel.freePort(),
                TUNNEL_START)) {
            try {
                tunnel.ensureUp();
            } catch (Tunnel.TunnelException e) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", false);
                out.put("error", "The tunnel did not start: " + e.getMessage() + ".");
                out.put("tunnelOutput", e.output());
                return out;
            }
            Map<String, Object> out = test(profile, password, tunnel.port());
            if (!Boolean.TRUE.equals(out.get("ok"))) {
                out.put("tunnelOutput", tunnel.lastOutput());
            }
            return out;
        }
    }

    private static Map<String, Object> test(ConnectionProfile profile, String password, int port) {
        Map<String, Object> out = new LinkedHashMap<>();
        try (Connection c = DataSourceFactory.connectDirectly(profile, password, port)) {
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
            out.put("riskyPrivileges", List.copyOf(grants.riskyPrivileges()));
            out.put("refused", profile.access() == AccessLevel.READ_ONLY && profile.requireReadOnlyGrants()
                    && grants.canWrite());
            out.put("schemas", schemas);
            out.put("advice", advice(profile, grants));
        } catch (SQLException e) {
            out.put("ok", false);
            out.put("error", ErrorMessages.describe(e, profile));
        }
        return out;
    }

    /** One or two sentences about whether the account fits the access level chosen. */
    static String advice(ConnectionProfile profile, GrantReport grants) {
        String risky = grants.risky() ? " It also has " + String.join(", ", grants.riskyPrivileges()) + ", which an "
                + "agent's account should not need: they reach the server's files, other sessions, stored routines or "
                + "other accounts." : "";
        if (profile.access() == AccessLevel.READ_ONLY && grants.canWrite()) {
            String can = "This account can also write (" + String.join(", ", grants.writePrivileges()) + ").";
            return profile.requireReadOnlyGrants()
                    ? can + " The server will refuse this connection: use an account that can only read, or switch "
                            + "off \"Refuse this connection if its account can write\"." + risky
                    : can + " The server still blocks writes, but an account with only SELECT is safer." + risky;
        }
        if (profile.access() == AccessLevel.READ_ONLY) {
            return "Good: this account can only read." + risky;
        }
        return grants.risky() ? "Connected." + risky
                : "Connected. Keep execute_write and execute_ddl on \"ask\" in your editor.";
    }
}
