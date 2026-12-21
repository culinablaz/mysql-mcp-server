package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

/**
 * The statement policy refused a statement. The message is written for the model: it says
 * what was wrong and, where possible, what to do instead.
 */
public class SqlRejectedException extends Exception {

    public SqlRejectedException(String message) {
        super(message);
    }

    public SqlRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
