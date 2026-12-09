package io.github.culinablaz.mysqlmcp.db;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ServerFlavorTest {

    @Test
    void detectsTheFlavorFromTheVersionString() {
        assertThat(ServerFlavor.fromVersion("11.4.14-MariaDB-ubu2404")).isEqualTo(ServerFlavor.MARIADB);
        assertThat(ServerFlavor.fromVersion("5.5.5-10.11.20-MariaDB")).isEqualTo(ServerFlavor.MARIADB);
        assertThat(ServerFlavor.fromVersion("8.4.13")).isEqualTo(ServerFlavor.MYSQL);
        assertThat(ServerFlavor.MARIADB.timeLimitAssignment(15)).isEqualTo("max_statement_time = 15");
        assertThat(ServerFlavor.MYSQL.timeLimitAssignment(15)).isEqualTo("max_execution_time = 15000");
    }
}
