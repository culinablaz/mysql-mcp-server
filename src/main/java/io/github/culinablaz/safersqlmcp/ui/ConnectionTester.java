package io.github.culinablaz.safersqlmcp.ui;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.config.TunnelCommand;
import io.github.culinablaz.safersqlmcp.db.DataSourceFactory;
import io.github.culinablaz.safersqlmcp.db.ErrorMessages;
import io.github.culinablaz.safersqlmcp.db.Tunnel;
import io.github.culinablaz.safersqlmcp.dialect.DialectDriver;
import io.github.culinablaz.safersqlmcp.dialect.Dialects;
import io.github.culinablaz.safersqlmcp.dialect.GrantReport;
import io.github.culinablaz.safersqlmcp.dialect.ServerDialect;

/** "Test connection" in the UI: connects once and reports version, grants and databases. */
final class ConnectionTester {

    private static final Duration TUNNEL_START = Duration.ofSeconds(30);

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
            DialectDriver driver = Dialects.of(profile);
            ServerDialect dialect = driver.attach(driver.identify(c));
            GrantReport grants = dialect.grants(c);
            List<String> schemas = dialect.userSchemas(c);
            out.put("ok", true);
            out.put("version", dialect.identity().versionText());
            out.put("product", dialect.productName());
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
                    : can + " The server still blocks writes, but an account with only SELECT is safer. Turn on "
                            + "\"Refuse this connection if its account can write\" to refuse it." + risky;
        }
        if (profile.access() == AccessLevel.READ_ONLY) {
            return "Good: this account can only read." + risky;
        }
        return grants.risky() ? "Connected." + risky
                : "Connected. Keep execute_write and execute_ddl on \"ask\" in your editor.";
    }
}
