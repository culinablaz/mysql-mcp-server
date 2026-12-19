package io.github.culinablaz.mysqlmcp.db;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;

/**
 * Turns driver exceptions into short messages the model can act on. Host, port, user and JDBC
 * URL never appear in them; the full exception goes to stderr instead.
 */
public final class ErrorMessages {

    private static final Pattern ACCOUNT = Pattern.compile("'[^'\\n]*'@'[^'\\n]*'|`[^`\\n]*`@`[^`\\n]*`");
    private static final Pattern JDBC_URL = Pattern.compile("jdbc:[a-z]+://\\S+", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLIENT_HOST = Pattern.compile("Host '[^'\\n]*'");
    private static final int MAX_LENGTH = 600;

    private ErrorMessages() {
    }

    /** Whether {@code e} says the statement ran past the time limit. */
    public static boolean isTimeout(SQLException e) {
        int code = e.getErrorCode();
        return e instanceof SQLTimeoutException || code == 3024 || code == 1969; // 1969: MariaDB max_statement_time
    }

    /** A message for a failed tool call on {@code profile}. */
    public static String describe(SQLException e, ConnectionProfile profile) {
        if (e.getCause() instanceof ConnectionUnavailableException unavailable) {
            return unavailable.getMessage();
        }
        if (isConnectionFailure(e)) {
            return "Could not connect to the database for connection '" + profile.name() + "' ("
                    + connectionProblem(e) + "). " + (profile.hasTunnel()
                            ? "It goes through a tunnel command; the user can see the tunnel's output with Test on "
                                    + "the setup page (open_setup)."
                            : "Check that the server is running and reachable.");
        }
        int code = e.getErrorCode();
        String message;
        if (isTimeout(e)) {
            int limit = profile.limits().queryTimeoutSeconds();
            message = "The statement ran longer than " + limit + " seconds and was stopped. Narrow it with an "
                    + "indexed WHERE or LIMIT, or check the plan with explain_query. If the answer needs a full scan, "
                    + "do not split it into smaller ranges to get around the limit: that puts the same load on the "
                    + "server, and each piece reads a different moment, so the total can be wrong. Tell the user it does not fit this connection's " + limit + "-second limit "
                    + "(they can add an index or raise queryTimeoutSeconds).";
        } else if (code == 1175) {
            message = "sql_safe_updates refused an UPDATE or DELETE whose WHERE clause does not use a key column. "
                    + "Add a WHERE condition on a key column, or a LIMIT.";
        } else if (code == 1045) {
            message = "Access denied: MySQL rejected the account configured for connection '" + profile.name()
                    + "'. Check its user and password in the server config.";
        } else {
            message = scrub(e.getMessage(), profile);
        }
        String state = e.getSQLState() == null ? "" : ", SQLSTATE " + e.getSQLState();
        return code == 0 && state.isEmpty() ? message : "Error " + code + state + ": " + message;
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
    public static String connectionProblem(Throwable t) {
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
            if (c instanceof SQLException sql && sql.getErrorCode() == 1045) {
                return "access denied";
            }
            if (c instanceof SQLException sql && sql.getErrorCode() == 1049) {
                return "unknown database";
            }
        }
        if (t instanceof SQLTransientConnectionException) {
            return "timed out waiting for a connection";
        }
        return t == null ? "unknown error" : t.getClass().getSimpleName();
    }

    /** Removes accounts, client hosts, URLs and the profile's host from a server message. */
    public static String scrub(String message, ConnectionProfile profile) {
        if (message == null || message.isBlank()) {
            return "unknown error";
        }
        String m = message.strip();
        int newline = m.indexOf('\n');
        if (newline > 0) {
            m = m.substring(0, newline).strip();
        }
        m = ACCOUNT.matcher(m).replaceAll("<account>");
        m = JDBC_URL.matcher(m).replaceAll("<jdbc-url>");
        m = CLIENT_HOST.matcher(m).replaceAll("Host <client>");
        String host = profile.host();
        if (host != null && host.length() >= 2) {
            m = Pattern.compile(Pattern.quote(host), Pattern.CASE_INSENSITIVE).matcher(m).replaceAll("<host>");
        }
        if (m.length() > MAX_LENGTH) {
            m = m.substring(0, MAX_LENGTH) + "...";
        }
        return m;
    }
}
