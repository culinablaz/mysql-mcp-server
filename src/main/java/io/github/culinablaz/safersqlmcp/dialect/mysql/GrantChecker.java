package io.github.culinablaz.safersqlmcp.dialect.mysql;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.culinablaz.safersqlmcp.dialect.GrantReport;

/**
 * Reads the effective grants of the connected account, including roles active in the session,
 * and sorts them into read-safe, extra and write-capable privileges.
 */
final class GrantChecker {

    /** Privileges a read-only profile is expected to have. */
    private static final Set<String> READ_SAFE = Set.of("USAGE", "SELECT", "SHOW VIEW", "SHOW DATABASES",
            "SHOW_ROUTINE", "SHOW CREATE ROUTINE");
    /** Privileges that cannot change data but that a read-only account should not need. */
    private static final Set<String> EXTRA = Set.of("PROCESS", "LOCK TABLES", "REFERENCES", "CREATE TEMPORARY TABLES",
            "REPLICATION CLIENT", "REPLICATION SLAVE", "REPLICATION_SLAVE_ADMIN", "BACKUP_ADMIN",
            "BINLOG MONITOR", "SLAVE MONITOR", "REPLICA MONITOR");
    /**
     * Privileges worth a warning on any connection, whatever its access level: server files (FILE), other sessions
     * and their statements (SUPER, PROCESS), stored code that runs with other rights (routines, EXECUTE), and handing
     * rights to other accounts (GRANT OPTION, CREATE USER). ALL PRIVILEGES includes them.
     */
    private static final Set<String> RISKY = Set.of("FILE", "SUPER", "PROCESS", "CREATE ROUTINE", "ALTER ROUTINE",
            "EXECUTE", "GRANT OPTION", "CREATE USER", "ALL", "ALL PRIVILEGES");

    private static final Pattern PRIVILEGE_GRANT = Pattern.compile("^GRANT (.+?) ON (.+?) TO (.+)$", Pattern.DOTALL);

    private GrantChecker() {
    }

    /**
     * @param rolesNeedUsing whether active roles' privileges show only with {@code USING} ({@link
     *     MySqlQuirk#ROLES_NEED_USING})
     */
    static GrantReport check(Connection connection, boolean rolesNeedUsing) throws SQLException {
        String sql = "SHOW GRANTS";
        if (rolesNeedUsing) {
            // On MySQL, active roles add privileges that plain SHOW GRANTS does not list. MariaDB
            // already includes the current role's grants and has no USING clause.
            String roles;
            try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery("SELECT CURRENT_ROLE()")) {
                roles = rs.next() ? rs.getString(1) : null;
            }
            if (roles != null && !roles.isBlank() && !roles.equalsIgnoreCase("NONE")) {
                sql = "SHOW GRANTS FOR CURRENT_USER() USING " + roles;
            }
        }
        List<String> lines = new ArrayList<>();
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                lines.add(rs.getString(1));
            }
        }
        return analyze(lines);
    }

    /** Classifies the privileges in {@code SHOW GRANTS} output lines. */
    static GrantReport analyze(List<String> grantLines) {
        Set<String> write = new TreeSet<>();
        Set<String> extra = new TreeSet<>();
        Set<String> risky = new TreeSet<>();
        for (String line : grantLines) {
            Matcher m = PRIVILEGE_GRANT.matcher(line.trim());
            if (!m.matches()) {
                continue; // role grant (GRANT `r`@`%` TO ...): its privileges appear via USING when active
            }
            List<String> privileges = privileges(m.group(1));
            if (m.group(3).toUpperCase(Locale.ROOT).contains("WITH GRANT OPTION")) {
                privileges.add("GRANT OPTION");
            }
            for (String privilege : privileges) {
                if (RISKY.contains(privilege)) {
                    risky.add(privilege.equals("ALL") ? "ALL PRIVILEGES" : privilege);
                }
                if (READ_SAFE.contains(privilege)) {
                    continue;
                }
                if (EXTRA.contains(privilege)) {
                    extra.add(privilege);
                } else {
                    write.add(privilege);
                }
            }
        }
        return new GrantReport(write, extra, risky);
    }

    /** Splits {@code SELECT, INSERT (`a`, `b`), SHOW VIEW} into names, dropping column lists. */
    private static List<String> privileges(String list) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        for (char c : list.toCharArray()) {
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                add(out, current);
                current.setLength(0);
            } else if (depth == 0) {
                current.append(c);
            }
        }
        add(out, current);
        return out;
    }

    private static void add(List<String> out, StringBuilder name) {
        String n = name.toString().trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        if (!n.isEmpty()) {
            out.add(n);
        }
    }
}
