package io.github.culinablaz.mysqlmcp.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class GrantCheckerTest {

    @Test
    void selectOnlyAccountIsReadOnly() {
        GrantReport report = GrantChecker.analyze(List.of(
                "GRANT USAGE ON *.* TO `mcp_ro`@`%`",
                "GRANT SELECT, SHOW VIEW ON `orders`.* TO `mcp_ro`@`%`",
                "GRANT SELECT (`id`, `name`) ON `orders`.`customers` TO `mcp_ro`@`%`"));
        assertThat(report.canWrite()).isFalse();
        assertThat(report.extraPrivileges()).isEmpty();
    }

    @Test
    void findsWritePrivilegesIncludingColumnGrantsAndGrantOption() {
        GrantReport report = GrantChecker.analyze(List.of(
                "GRANT USAGE ON *.* TO `u`@`%`",
                "GRANT SELECT, INSERT (`a`, `b`) ON `app`.`t` TO `u`@`%`",
                "GRANT SELECT ON `app`.* TO `u`@`%` WITH GRANT OPTION",
                "GRANT EXECUTE ON PROCEDURE `app`.`p` TO `u`@`%`"));
        assertThat(report.writePrivileges()).containsExactlyInAnyOrder("INSERT", "GRANT OPTION", "EXECUTE");
    }

    @Test
    void separatesNonWritingExtras() {
        GrantReport report = GrantChecker.analyze(List.of(
                "GRANT PROCESS, REPLICATION CLIENT ON *.* TO `u`@`%`",
                "GRANT SELECT, LOCK TABLES ON `app`.* TO `u`@`%`"));
        assertThat(report.canWrite()).isFalse();
        assertThat(report.extraPrivileges()).containsExactlyInAnyOrder("PROCESS", "REPLICATION CLIENT", "LOCK TABLES");
    }

    @Test
    void treatsAdminAndUnknownDynamicPrivilegesAsWrites() {
        GrantReport report = GrantChecker.analyze(List.of(
                "GRANT ALL PRIVILEGES ON *.* TO `root`@`localhost` WITH GRANT OPTION",
                "GRANT APPLICATION_PASSWORD_ADMIN,SYSTEM_VARIABLES_ADMIN ON *.* TO `root`@`localhost`",
                "GRANT PROXY ON ``@`` TO `root`@`localhost` WITH GRANT OPTION",
                "GRANT FILE ON *.* TO `root`@`localhost`"));
        assertThat(report.writePrivileges()).contains("ALL PRIVILEGES", "GRANT OPTION",
                "APPLICATION_PASSWORD_ADMIN", "SYSTEM_VARIABLES_ADMIN", "PROXY", "FILE");
    }

    @Test
    void ignoresRoleGrantLines() {
        GrantReport report = GrantChecker.analyze(List.of(
                "GRANT USAGE ON *.* TO `u`@`%`",
                "GRANT `app_writer`@`%` TO `u`@`%`"));
        assertThat(report.canWrite()).isFalse();
    }
}
