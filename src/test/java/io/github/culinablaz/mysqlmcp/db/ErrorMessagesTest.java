package io.github.culinablaz.mysqlmcp.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.mysqlmcp.TestProfiles;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;

class ErrorMessagesTest {

    private final ConnectionProfile profile = TestProfiles.builder("staging")
            .host("staging-mysql.internal", 3306).user("mcp_ro", "pw").build();

    @Test
    void removesAccountsHostsAndUrls() {
        SQLException e = new SQLException("SELECT command denied to user 'mcp_ro'@'10.1.2.3' for table "
                + "'secrets' on staging-mysql.internal via jdbc:mysql://staging-mysql.internal:3306/orders", "42000", 1142);
        String message = ErrorMessages.describe(e, profile);
        assertThat(message)
                .startsWith("Error 1142, SQLSTATE 42000:")
                .contains("<account>", "<jdbc-url>", "<host>")
                .doesNotContain("mcp_ro", "10.1.2.3", "staging-mysql.internal", "jdbc:mysql");
    }

    @Test
    void accessDeniedNeverEchoesTheAccount() {
        SQLException e = new SQLException("Access denied for user 'mcp_ro'@'172.17.0.1' (using password: YES)",
                "28000", 1045);
        assertThat(ErrorMessages.describe(e, profile))
                .contains("Access denied", "staging")
                .doesNotContain("mcp_ro", "172.17.0.1");
    }

    @Test
    void connectionFailuresAreSummarized() {
        SQLException refused = new SQLException("Communications link failure to staging-mysql.internal", "08S01", 0,
                new ConnectException("Connection refused"));
        assertThat(ErrorMessages.describe(refused, profile))
                .contains("Could not connect", "connection refused")
                .doesNotContain("staging-mysql.internal");

        SQLException unknownHost = new SQLTransientConnectionException("mysql-staging - Connection is not available",
                null, 0, new SQLException("x", "08001", 0, new UnknownHostException("staging-mysql.internal")));
        assertThat(ErrorMessages.describe(unknownHost, profile)).contains("unknown host")
                .doesNotContain("staging-mysql.internal");
    }

    @Test
    void timeoutsAndSafeUpdatesGetActionableMessages() {
        assertThat(ErrorMessages.describe(new SQLTimeoutException("Statement cancelled due to timeout"), profile))
                .contains("ran longer than 15 seconds", "do not split it", "total can be wrong", "15-second limit", "queryTimeoutSeconds");
        assertThat(ErrorMessages.describe(new SQLException("Query execution was interrupted, maximum statement "
                + "execution time exceeded", "HY000", 3024), profile)).contains("ran longer than");
        assertThat(ErrorMessages.describe(new SQLException("Query execution was interrupted (max_statement_time "
                + "exceeded)", "70100", 1969), profile)).contains("ran longer than");
        assertThat(ErrorMessages.describe(new SQLException("You are using safe update mode ... Preferences -> SQL "
                + "Editor and reconnect.", "HY000", 1175), profile))
                .contains("key column")
                .doesNotContain("Preferences");
    }

    @Test
    void keepsOnlyTheFirstLineAndCapsLength() {
        String scrubbed = ErrorMessages.scrub("first line\nsecond line with details", profile);
        assertThat(scrubbed).isEqualTo("first line");
        assertThat(ErrorMessages.scrub("x".repeat(2000), profile)).hasSizeLessThan(700);
    }
}
