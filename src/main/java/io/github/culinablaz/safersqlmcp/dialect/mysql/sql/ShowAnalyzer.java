package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;


/**
 * Finds the schemas and tables a SHOW statement refers to. JSqlParser does not cover most SHOW
 * forms, so this reads the tokens of the common ones. A schema-wide reference such as
 * {@code SHOW TABLES FROM db} is returned as table {@code *} in that schema.
 */
final class ShowAnalyzer {

    /**
     * SHOW forms that never name a schema or table. PROCESSLIST is not one of them: it shows the SQL
     * other sessions run, which can carry values from any table, so a profile that limits reach
     * refuses it like any other form whose tables are unknown.
     */
    private static final Set<String> NO_OBJECTS = Set.of(
            "DATABASES", "SCHEMAS", "VARIABLES", "STATUS", "WARNINGS", "ERRORS", "COUNT", "GRANTS", "ENGINES",
            "CHARACTER", "CHARSET", "COLLATION", "PLUGINS", "PRIVILEGES", "PROFILES", "PROFILE");

    private ShowAnalyzer() {
    }

    /**
     * Whether a WHERE clause holds a subquery: {@code (SELECT ...)}, {@code (WITH ...)}, and MySQL's
     * {@code (TABLE t)} and {@code (VALUES ...)}. It reads rows like any query, and a SHOW gives them away
     * through which lines it lists or an error message.
     */
    static boolean hasSubquery(List<Token> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.isWord("SELECT") || (i > 0 && tokens.get(i - 1).is(TokenType.LPAREN)
                    && (t.isWord("TABLE") || t.isWord("WITH") || t.isWord("VALUES")))) {
                return true;
            }
        }
        return false;
    }

    /** The referenced tables, or {@code null} when this form is not understood. */
    static Set<TableRef> tables(List<Token> tokens) {
        if (hasSubquery(tokens)) {
            return null; // it can read any table
        }
        int i = 1;
        while (i < tokens.size() && (tokens.get(i).isWord("FULL") || tokens.get(i).isWord("EXTENDED")
                || tokens.get(i).isWord("GLOBAL") || tokens.get(i).isWord("SESSION"))) {
            i++;
        }
        if (i >= tokens.size() || !tokens.get(i).is(TokenType.WORD)) {
            return null;
        }
        String what = tokens.get(i).upper();
        if (NO_OBJECTS.contains(what)) {
            return Set.of();
        }
        switch (what) {
            case "TABLES", "TRIGGERS", "EVENTS":
                return schemaWide(tokens, i + 1);
            case "TABLE":
            case "OPEN":
                if (i + 1 < tokens.size() && (tokens.get(i + 1).isWord("STATUS") || tokens.get(i + 1).isWord("TABLES"))) {
                    return schemaWide(tokens, i + 2);
                }
                return null;
            case "COLUMNS", "FIELDS", "INDEX", "INDEXES", "KEYS":
                return tableThenSchema(tokens, i + 1);
            case "CREATE":
                if (i + 1 < tokens.size() && (tokens.get(i + 1).isWord("TABLE") || tokens.get(i + 1).isWord("VIEW"))) {
                    Name name = name(tokens, i + 2);
                    return name == null || name.next != tokens.size() ? null : Set.of(name.ref);
                }
                if (i + 1 < tokens.size() && (tokens.get(i + 1).isWord("DATABASE") || tokens.get(i + 1).isWord("SCHEMA"))) {
                    int at = i + 2;
                    if (at + 2 < tokens.size() && tokens.get(at).isWord("IF") && tokens.get(at + 1).isWord("NOT")
                            && tokens.get(at + 2).isWord("EXISTS")) {
                        at += 3;
                    }
                    Name db = name(tokens, at);
                    return db == null || db.ref.schema() != null || db.next != tokens.size() ? null
                            : Set.of(new TableRef(db.ref.name(), "*"));
                }
                return null;
            case "PROCEDURE", "FUNCTION":
                return routinesOfOneSchema(tokens, i + 1);
            default:
                return null;
        }
    }

    /**
     * {@code SHOW {PROCEDURE|FUNCTION} STATUS WHERE Db = 'db'}: the routines of one schema. Without
     * that exact filter the list spans every schema, so it is left unknown.
     */
    private static Set<TableRef> routinesOfOneSchema(List<Token> tokens, int i) {
        if (i + 5 != tokens.size() || !tokens.get(i).isWord("STATUS") || !tokens.get(i + 1).isWord("WHERE")
                || !tokens.get(i + 2).isWord("DB") || !tokens.get(i + 3).isOperator("=")
                || !tokens.get(i + 4).is(TokenType.STRING)) {
            return null;
        }
        String literal = tokens.get(i + 4).text();
        if (literal.length() < 2 || literal.charAt(0) != '\'' || literal.indexOf('\\') >= 0) {
            return null;
        }
        String db = literal.substring(1, literal.length() - 1).replace("''", "'");
        return db.isEmpty() ? null : Set.of(new TableRef(db, "*"));
    }

    /** {@code [FROM|IN db] [LIKE 'x' | WHERE ...]} */
    private static Set<TableRef> schemaWide(List<Token> tokens, int i) {
        if (i < tokens.size() && (tokens.get(i).isWord("FROM") || tokens.get(i).isWord("IN"))) {
            Name db = name(tokens, i + 1);
            if (db == null || db.ref.schema() != null) {
                return null;
            }
            return Set.of(new TableRef(db.ref.name(), "*"));
        }
        return Set.of(new TableRef(null, "*"));
    }

    /** {@code {FROM|IN} [db.]tbl [{FROM|IN} db] [LIKE ... | WHERE ...]} */
    private static Set<TableRef> tableThenSchema(List<Token> tokens, int i) {
        if (i >= tokens.size() || !(tokens.get(i).isWord("FROM") || tokens.get(i).isWord("IN"))) {
            return null;
        }
        Name table = name(tokens, i + 1);
        if (table == null) {
            return null;
        }
        TableRef ref = table.ref;
        int j = table.next;
        if (j < tokens.size() && (tokens.get(j).isWord("FROM") || tokens.get(j).isWord("IN"))) {
            Name db = name(tokens, j + 1);
            if (db == null || db.ref.schema() != null) {
                return null;
            }
            ref = new TableRef(db.ref.name(), ref.name());
        }
        Set<TableRef> out = new LinkedHashSet<>();
        out.add(ref);
        return out;
    }

    private record Name(TableRef ref, int next) {
    }

    /** Reads {@code name} or {@code schema.name} starting at {@code i}. */
    private static Name name(List<Token> tokens, int i) {
        if (i >= tokens.size() || !isName(tokens.get(i))) {
            return null;
        }
        String first = Names.unquote(tokens.get(i));
        if (i + 2 < tokens.size() && tokens.get(i + 1).is(TokenType.DOT) && isName(tokens.get(i + 2))) {
            return new Name(new TableRef(first, Names.unquote(tokens.get(i + 2))), i + 3);
        }
        return new Name(new TableRef(null, first), i + 1);
    }

    private static boolean isName(Token t) {
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT);
    }
}
