package io.github.culinablaz.mysqlmcp.sql;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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

    /** The referenced tables, or {@code null} when this form is not understood. */
    static Set<TableRef> tables(List<Token> tokens) {
        for (Token t : tokens) {
            if (t.isWord("SELECT")) {
                return null; // a subquery in a WHERE clause; leave it to the grants
            }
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
                return null;
            default:
                return null;
        }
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
        String first = TableRef.unquote(tokens.get(i));
        if (i + 2 < tokens.size() && tokens.get(i + 1).is(TokenType.DOT) && isName(tokens.get(i + 2))) {
            return new Name(new TableRef(first, TableRef.unquote(tokens.get(i + 2))), i + 3);
        }
        return new Name(new TableRef(null, first), i + 1);
    }

    private static boolean isName(Token t) {
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT);
    }
}
