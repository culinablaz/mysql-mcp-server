package io.github.culinablaz.safersqlmcp.db;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.dialect.Dialects;

/**
 * Turns driver exceptions into short messages the model can act on. Host, port, user and JDBC
 * URL never appear in them; the full exception goes to stderr instead.
 */
public final class ErrorMessages {

    private static final Pattern ACCOUNT = Pattern.compile("'[^'\\n]*'@'[^'\\n]*'|`[^`\\n]*`@`[^`\\n]*`");
    private static final Pattern JDBC_URL = Pattern.compile("jdbc:[a-z]+://\\S+", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLIENT_HOST = Pattern.compile("Host '[^'\\n]*'");
    /** PostgreSQL names the account in quotes: {@code for user "app"}, {@code role "app"}. */
    private static final Pattern PG_ACCOUNT = Pattern.compile("\\b(user|role) \"[^\"\\n]*\"");
    private static final int MAX_LENGTH = 600;

    /**
     * Server messages that quote a value from a row: a duplicate key, a value that does not convert. The value
     * runs to the last quote before the words that follow it, so a quote inside it does not end it early.
     */
    private static final List<Pattern> QUOTED_VALUES = List.of(
            Pattern.compile("(Duplicate entry )'.*'( for key)", Pattern.DOTALL),
            Pattern.compile("(value: )'.*'( for (?:column|function) )", Pattern.DOTALL),
            Pattern.compile("(value: )'.*'()$", Pattern.DOTALL),
            Pattern.compile("(Illegal \\S+ )'.*'( value found)", Pattern.DOTALL),
            Pattern.compile("(XPATH syntax error: )'.*'()", Pattern.DOTALL),
            Pattern.compile("(character string: )'.*'()", Pattern.DOTALL),
            Pattern.compile("(illegal value )'.*'( when converting)", Pattern.DOTALL),
            // PostgreSQL ends a message with the value in double quotes: invalid input syntax for type integer:
            // "abc", invalid input value for enum mood: "x". Its DETAIL line, which quotes whole rows, is never sent.
            // PgJDBC puts Hint, Position and Where on lines of their own after it.
            Pattern.compile("(: )\".*?\"()(?=$|\\n  [A-Z][A-Za-z ]*: )", Pattern.DOTALL));
    /**
     * The errors behind those messages (duplicate entry, incorrect, truncated or illegal value, invalid
     * character string), for a server that words them another way, such as in another language.
     */
    private static final Set<Integer> QUOTES_A_VALUE = Set.of(1062, 1586, 1292, 1300, 1366, 1367, 1411, 1525, 1918);

    private ErrorMessages() {
    }

    /** Whether {@code e} says the statement ran past the time limit. */
    public static boolean isTimeout(SQLException e, ConnectionProfile profile) {
        return e instanceof SQLTimeoutException || Dialects.of(profile).isTimeout(e);
    }

    /** A message for a failed tool call on {@code profile}. */
    public static String describe(SQLException e, ConnectionProfile profile) {
        if (e.getCause() instanceof ConnectionUnavailableException unavailable) {
            return unavailable.getMessage();
        }
        if (isConnectionFailure(e)) {
            return "Could not connect to the database for connection '" + profile.name() + "' ("
                    + connectionProblem(e, profile) + "). " + (profile.hasTunnel()
                            ? "It goes through a tunnel command; the user can see the tunnel's output with Test on "
                                    + "the setup page (open_setup)."
                            : "Check that the server is running and reachable.");
        }
        int code = e.getErrorCode();
        String known = Dialects.of(profile).knownError(e, profile);
        String message;
        if (isTimeout(e, profile)) {
            int limit = profile.limits().queryTimeoutSeconds();
            message = "The statement ran longer than " + limit + " seconds and was stopped. Narrow it with an "
                    + "indexed WHERE or LIMIT, or check the plan with explain_query. If the answer needs a full scan, "
                    + "do not split it into smaller ranges to get around the limit: that puts the same load on the "
                    + "server, and each piece reads a different moment, so the total can be wrong. Tell the user it does not fit this connection's " + limit + "-second limit "
                    + "(they can add an index or raise queryTimeoutSeconds).";
        } else if (known != null) {
            message = known;
        } else {
            message = scrub(e.getMessage(), code, profile);
        }
        String state = e.getSQLState() == null ? "" : ", SQLSTATE " + e.getSQLState();
        if (code == 0) {
            // PostgreSQL has no error numbers, only SQLSTATEs.
            return state.isEmpty() ? message : "SQLSTATE " + e.getSQLState() + ": " + message;
        }
        return "Error " + code + state + ": " + message;
    }

    /** Whether {@code e} means the database could not be reached at all. */
    public static boolean isConnectionFailure(SQLException e) {
        if (e instanceof SQLTransientConnectionException || e instanceof SQLNonTransientConnectionException) {
            return true;
        }
        String state = e.getSQLState();
        return state != null && state.startsWith("08");
    }

    /** A short description of why connecting failed, without host names. */
    public static String connectionProblem(Throwable t, ConnectionProfile profile) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof UnknownHostException) {
                return "unknown host";
            }
            if (c instanceof ConnectException || c instanceof NoRouteToHostException) {
                return "connection refused or unreachable";
            }
            if (c instanceof SocketTimeoutException) {
                return "connection timed out";
            }
            if (c instanceof SSLException) {
                return "TLS handshake failed";
            }
            if (c instanceof SQLException sql && Dialects.of(profile).loginProblem(sql) != null) {
                return Dialects.of(profile).loginProblem(sql);
            }
        }
        if (t instanceof SQLTransientConnectionException) {
            return "timed out waiting for a connection";
        }
        return t == null ? "unknown error" : t.getClass().getSimpleName();
    }

    /** {@link #scrub(String, int, ConnectionProfile)} for a message with no error code. */
    public static String scrub(String message, ConnectionProfile profile) {
        return scrub(message, 0, profile);
    }

    /**
     * Removes accounts, client hosts, URLs and the profile's host from a server message, and on a connection
     * with masked columns the row values the server quotes in it.
     */
    public static String scrub(String message, int code, ConnectionProfile profile) {
        if (message == null || message.isBlank()) {
            return "unknown error";
        }
        String m = message.strip();
        if (!profile.maskColumns().isEmpty()) {
            m = hideValues(m, code);
        }
        int newline = m.indexOf('\n');
        if (newline > 0) {
            m = m.substring(0, newline).strip();
        }
        m = ACCOUNT.matcher(m).replaceAll("<account>");
        m = JDBC_URL.matcher(m).replaceAll("<jdbc-url>");
        m = CLIENT_HOST.matcher(m).replaceAll("Host <client>");
        m = PG_ACCOUNT.matcher(m).replaceAll("$1 <account>");
        String host = profile.host();
        if (host != null && host.length() >= 2) {
            m = Pattern.compile(Pattern.quote(host), Pattern.CASE_INSENSITIVE).matcher(m).replaceAll("<host>");
        }
        if (m.length() > MAX_LENGTH) {
            m = m.substring(0, MAX_LENGTH) + "...";
        }
        return m;
    }

    /**
     * A server message without the values it quotes. The server names the value that broke a unique key or
     * did not convert, and that can be a stored value of a masked column the statement never named:
     * {@code UPDATE t SET grp = 1} on a key over {@code (grp, token)}, or {@code ALTER TABLE t MODIFY token INT}.
     * Which column a quoted value comes from cannot be told from the message, so with masks none is shown.
     */
    static String hideValues(String message, int code) {
        String m = message;
        boolean hidden = false;
        for (Pattern p : QUOTED_VALUES) {
            Matcher matcher = p.matcher(m);
            if (matcher.find()) {
                m = matcher.replaceFirst("$1'***'$2");
                hidden = true;
            }
        }
        if (!hidden && QUOTES_A_VALUE.contains(code)) {
            return "The server refused a value (a duplicate key, or a value that does not fit the column). Its "
                    + "message is not shown: it quotes the value, and this connection masks columns.";
        }
        return m;
    }
}
