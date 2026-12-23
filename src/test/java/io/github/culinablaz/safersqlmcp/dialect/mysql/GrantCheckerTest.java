package io.github.culinablaz.safersqlmcp.dialect.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import io.github.culinablaz.safersqlmcp.dialect.GrantReport;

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
    void namesRiskyPrivilegesWhateverTheAccessLevel() {
        GrantReport report = GrantChecker.analyze(List.of(
                "GRANT SELECT, INSERT, UPDATE, DELETE, EXECUTE, CREATE ROUTINE ON `app`.* TO `u`@`%`",
                "GRANT FILE, PROCESS ON *.* TO `u`@`%`",
                "GRANT SELECT ON `crm`.* TO `u`@`%` WITH GRANT OPTION"));
        assertThat(report.riskyPrivileges()).containsExactly("CREATE ROUTINE", "EXECUTE", "FILE", "GRANT OPTION",
                "PROCESS");
        assertThat(GrantChecker.analyze(List.of("GRANT ALL ON `app`.* TO `u`@`%`")).riskyPrivileges())
                .containsExactly("ALL PRIVILEGES");
        GrantReport plain = GrantChecker.analyze(List.of(
                "GRANT SELECT, INSERT, UPDATE, DELETE, SHOW VIEW ON `app`.* TO `u`@`%`"));
        assertThat(plain.risky()).isFalse();
        assertThat(plain.canWrite()).isTrue();
    }

    @Test
    void readsMariaDbOutputIncludingTheActiveRole() {
        GrantReport report = GrantChecker.analyze(List.of(
                "GRANT `writer_role` TO `role_ro`@`%`",
                "GRANT USAGE ON *.* TO `role_ro`@`%` IDENTIFIED BY PASSWORD '*D821809F681A40A6E379B50D0463EFAE20BDD122'",
                "GRANT SELECT ON `app`.* TO `role_ro`@`%`",
                "GRANT USAGE ON *.* TO `writer_role`",
                "GRANT SELECT, INSERT ON `app`.* TO `writer_role`",
                "SET DEFAULT ROLE `writer_role` FOR `role_ro`@`%`"));
        assertThat(report.writePrivileges()).containsExactly("INSERT");
        assertThat(GrantChecker.analyze(List.of("GRANT SLAVE MONITOR, SHOW CREATE ROUTINE ON *.* TO `u`@`%`"))
                .extraPrivileges()).containsExactly("SLAVE MONITOR");
    }

    @Test
    void ignoresRoleGrantLines() {
        GrantReport report = GrantChecker.analyze(List.of(
                "GRANT USAGE ON *.* TO `u`@`%`",
                "GRANT `app_writer`@`%` TO `u`@`%`"));
        assertThat(report.canWrite()).isFalse();
    }
}
