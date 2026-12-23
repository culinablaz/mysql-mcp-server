package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

import java.util.List;

import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;

/** Reads MySQL names: backtick quoting, one- and two-part names. */
final class Names {

    private Names() {
    }

    /**
     * Parses a name such as {@code t}, {@code db.t} or {@code `my db`.`t`} as printed by
     * JSqlParser. Returns {@code null} when the text is not a one- or two-part name.
     */
    static TableRef parse(String qualifiedName) {
        List<Token> tokens;
        try {
            tokens = SqlLexer.tokenize(qualifiedName, true);
        } catch (SqlRejectedException e) {
            return null;
        }
        if (tokens.size() == 1 && isName(tokens.get(0))) {
            return new TableRef(null, unquote(tokens.get(0)));
        }
        if (tokens.size() == 3 && isName(tokens.get(0)) && tokens.get(1).is(TokenType.DOT) && isName(tokens.get(2))) {
            return new TableRef(unquote(tokens.get(0)), unquote(tokens.get(2)));
        }
        return null;
    }

    private static boolean isName(Token t) {
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT);
    }

    static String unquote(Token t) {
        return t.name();
    }

}
