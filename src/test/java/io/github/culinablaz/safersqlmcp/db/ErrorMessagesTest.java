package io.github.culinablaz.safersqlmcp.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.safersqlmcp.TestProfiles;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;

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
    void mixedCollationsSayHowToFixTheStatement() {
        SQLException e = new SQLException("Illegal mix of collations (utf8mb4_unicode_ci,IMPLICIT) and "
                + "(utf8mb4_general_ci,IMPLICIT) for operation '='", "HY000", 1267);
        assertThat(ErrorMessages.describe(e, profile))
                .startsWith("Error 1267, SQLSTATE HY000: Illegal mix of collations (utf8mb4_unicode_ci,IMPLICIT) and "
                        + "(utf8mb4_general_ci,IMPLICIT) for operation '='. ")
                .contains("COLLATE utf8mb4_unicode_ci", "describe_table");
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

    /** With masked columns, the values a server message quotes are hidden; names of keys and columns stay. */
    @Test
    void masksHideTheValuesTheServerQuotes() {
        ConnectionProfile masked = TestProfiles.builder("masked").maskColumns("token").build();
        assertThat(ErrorMessages.describe(new SQLException("Duplicate entry '1-secret-token' for key 'm_pairs.uq'",
                "23000", 1062), masked))
                .isEqualTo("Error 1062, SQLSTATE 23000: Duplicate entry '***' for key 'm_pairs.uq'");
        assertThat(ErrorMessages.describe(new SQLException(
                "Incorrect integer value: 'secret-token' for column 'token' at row 1", "HY000", 1366), masked))
                .isEqualTo("Error 1366, SQLSTATE HY000: Incorrect integer value: '***' for column 'token' at row 1");
        assertThat(ErrorMessages.describe(new SQLException("Truncated incorrect INTEGER value: 'secret-token'",
                "22007", 1292), masked))
                .isEqualTo("Error 1292, SQLSTATE 22007: Truncated incorrect INTEGER value: '***'");
        assertThat(ErrorMessages.describe(new SQLException("XPATH syntax error: '~secret-token'", "HY000", 1105),
                masked)).isEqualTo("Error 1105, SQLSTATE HY000: XPATH syntax error: '***'");
        // A value with quotes, the following words or a line break in it does not end the match early.
        for (String value : new String[] {"it's", "a' for key 'b", "line one\nsecret-token", "x' for column 'y"}) {
            assertThat(ErrorMessages.describe(new SQLException("Duplicate entry '" + value + "' for key 'uq'",
                    "23000", 1062), masked)).as(value).endsWith(": Duplicate entry '***' for key 'uq'");
            assertThat(ErrorMessages.describe(new SQLException("Incorrect integer value: '" + value
                    + "' for column 'token' at row 1", "HY000", 1366), masked)).as(value)
                    .endsWith(": Incorrect integer value: '***' for column 'token' at row 1");
        }
        // PostgreSQL quotes the value in double quotes at the end, before PgJDBC's Hint and Position lines.
        for (String value : new String[] {"secret-token", "line one\nsecret-token", "a\" b"}) {
            assertThat(ErrorMessages.describe(new SQLException("ERROR: invalid input syntax for type integer: \""
                    + value + "\"\n  Position: 31", "22P02"), masked)).as(value)
                    .endsWith("invalid input syntax for type integer: '***'").doesNotContain("secret");
        }
        assertThat(ErrorMessages.describe(new SQLException("ERROR: column \"token\" does not exist", "42703"), masked))
                .contains("column \"token\" does not exist");
        // The same errors worded another way (a server set to another language) show no message at all.
        assertThat(ErrorMessages.describe(new SQLException("Doppelter Eintrag 'secret-token' f\u00fcr Schl\u00fcssel 'uq'",
                "23000", 1062), masked)).contains("not shown").doesNotContain("secret-token");
        // Other messages, and connections without masks, are as before.
        assertThat(ErrorMessages.describe(new SQLException("Table 'app.nope' doesn't exist", "42S02", 1146), masked))
                .contains("Table 'app.nope' doesn't exist");
        assertThat(ErrorMessages.describe(new SQLException("Duplicate entry '7' for key 'PRIMARY'", "23000", 1062),
                profile)).contains("Duplicate entry '7' for key 'PRIMARY'");
    }
}
