package io.github.culinablaz.mysqlmcp.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SqlLexerTest {

    private static List<String> texts(String sql) throws SqlRejectedException {
        return SqlLexer.tokenize(sql, true).stream().map(Token::text).toList();
    }

    @Test
    void splitsWordsOperatorsAndLiterals() throws Exception {
        assertThat(texts("SELECT a, b<=>c FROM `t``x` WHERE s = 'it''s' AND d->>'$.a' >= 1.5e3"))
                .containsExactly("SELECT", "a", ",", "b", "<=>", "c", "FROM", "`t``x`", "WHERE", "s", "=", "'it''s'",
                        "AND", "d", "->>", "'$.a'", ">=", "1.5e3");
    }

    @Test
    void mysqlCommentsAreSkipped() throws Exception {
        assertThat(texts("SELECT 1 # hash comment\n, 2 -- dash comment\n, 3 /* block */ , 4 --"))
                .containsExactly("SELECT", "1", ",", "2", ",", "3", ",", "4");
    }

    @Test
    void doubleDashWithoutSpaceIsNotAComment() throws Exception {
        // MySQL reads 1 --1 as 1 - (-1); JSqlParser would treat --1 ... as a comment.
        assertThat(texts("SELECT 1 --1 INTO OUTFILE '/tmp/x'"))
                .containsExactly("SELECT", "1", "-", "-", "1", "INTO", "OUTFILE", "'/tmp/x'");
    }

    @Test
    void backslashEscapesDependOnMode() throws Exception {
        assertThat(SqlLexer.tokenize("SELECT 'a\\'b'", true)).hasSize(2);
        assertThatThrownBy(() -> SqlLexer.tokenize("SELECT 'a\\'b'", false))
                .isInstanceOf(SqlRejectedException.class)
                .hasMessageContaining("unterminated");
    }

    @Test
    void literalPrefixes() throws Exception {
        List<Token> tokens = SqlLexer.tokenize("SELECT X'0F', b'101', N'abc', _utf8mb4'x', 0x1F, 0b101, 1abc", true);
        assertThat(tokens).extracting(Token::type).containsExactly(
                TokenType.WORD,
                TokenType.HEX_BIT_LITERAL, TokenType.COMMA,
                TokenType.HEX_BIT_LITERAL, TokenType.COMMA,
                TokenType.STRING, TokenType.COMMA,
                TokenType.WORD, TokenType.STRING, TokenType.COMMA,
                TokenType.NUMBER, TokenType.COMMA,
                TokenType.NUMBER, TokenType.COMMA,
                TokenType.WORD);
    }

    @Test
    void variables() throws Exception {
        List<Token> tokens = SqlLexer.tokenize("SELECT @a, @'b c', @`d`, @@session.sql_mode, @@version", true);
        assertThat(tokens).filteredOn(t -> t.type() != TokenType.COMMA).extracting(Token::type).containsExactly(
                TokenType.WORD, TokenType.USER_VAR, TokenType.USER_VAR, TokenType.USER_VAR, TokenType.SYSTEM_VAR,
                TokenType.SYSTEM_VAR);
    }

    @Test
    void recordsWhetherWhitespaceSeparatesTokens() throws Exception {
        List<Token> tokens = SqlLexer.tokenize("a.b c/**/d", true);
        assertThat(tokens).extracting(Token::spaceBefore).containsExactly(true, false, false, true, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT 1 /*!50000 INTO OUTFILE '/tmp/x' */",
        "SELECT 1 /*! INTO OUTFILE '/tmp/x' */",
        "SELECT /*+ MAX_EXECUTION_TIME(100000) */ * FROM t",
        "SELECT 1 /*M!100000 INTO OUTFILE '/tmp/x' */",
        "SELECT 1 /* unterminated",
        "SELECT 'unterminated",
        "SELECT `unterminated",
        "SELECT \"unterminated",
        "SELECT X'0F",
        "SELECT 1\u0000",
        "SELECT \u00011",
        "SELECT '\uD800'",
    })
    void rejectsDangerousOrMalformedInput(String sql) {
        assertThatThrownBy(() -> SqlLexer.tokenize(sql, true)).isInstanceOf(SqlRejectedException.class);
    }

    @Test
    void controlCharactersAreFineInsideStrings() throws Exception {
        assertThat(texts("SELECT 'a\tb\nc'")).containsExactly("SELECT", "'a\tb\nc'");
    }
}
