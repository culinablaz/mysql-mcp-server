package io.github.culinablaz.safersqlmcp.dialect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class DialectsTest {

    private enum Flag { A, B, C }

    @Test
    void findsTheDriverByTypeOrAliasIgnoringCase() {
        assertThat(Dialects.find("mysql")).get().extracting(DialectDriver::type).isEqualTo("mysql");
        assertThat(Dialects.find(" MariaDB ")).get().extracting(DialectDriver::type).isEqualTo("mysql");
        assertThat(Dialects.find("PostgreSQL")).get().extracting(DialectDriver::type).isEqualTo("postgres");
        assertThat(Dialects.find("oracle")).isEmpty();
        assertThat(Dialects.find(null)).isEmpty();
        assertThat(Dialects.typeNames()).contains("mysql", "mariadb", "postgres", "postgresql");
    }

    @Test
    void quirkRowsAddUpForTheServersProductAndVersion() {
        QuirkTable<Flag> table = QuirkTable.builder(Flag.class)
                .since("db", ServerVersion.of(2, 0, 0), Flag.A)
                .range("db", ServerVersion.of(1, 0, 0), ServerVersion.of(3, 0, 0), Flag.B)
                .since("other", ServerVersion.of(1, 0, 0), Flag.C)
                .build();
        assertThat(table.lookup(server("db", 1, 5))).containsExactly(Flag.B);
        assertThat(table.lookup(server("db", 2, 0))).containsExactly(Flag.A, Flag.B);
        assertThat(table.lookup(server("db", 3, 0))).containsExactly(Flag.A);
        assertThat(table.lookup(server("other", 9, 0))).containsExactly(Flag.C);
        assertThat(table.lookup(server("unknown", 9, 0))).isEmpty();
        assertThatThrownBy(() -> QuirkTable.builder(Flag.class)
                .range("db", ServerVersion.of(2, 0, 0), ServerVersion.of(2, 0, 0), Flag.A))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void versionsParseAndCompareAsNumbers() {
        assertThat(ServerVersion.parse("8.0.36-0ubuntu")).isEqualTo(ServerVersion.of(8, 0, 36));
        assertThat(ServerVersion.parse("16.4")).isEqualTo(ServerVersion.of(16, 4, 0));
        assertThat(ServerVersion.parse("dev build")).isEqualTo(ServerVersion.UNKNOWN);
        assertThat(ServerVersion.of(8, 0, 18).atLeast(ServerVersion.of(8, 0, 9))).isTrue();
        assertThat(ServerVersion.of(10, 11, 0).atLeast(ServerVersion.of(10, 2, 0))).isTrue();
    }

    private static ServerIdentity server(String product, int major, int minor) {
        ServerVersion v = ServerVersion.of(major, minor, 0);
        return new ServerIdentity(product, v, v.toString());
    }
}
