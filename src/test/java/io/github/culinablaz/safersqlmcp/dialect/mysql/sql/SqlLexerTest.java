package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;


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

    /** MySQL's whitespace is exactly space, tab, newline, vertical tab, form feed and carriage return. */
    @Test
    void whitespaceIsMysqlsSixCharacters() throws Exception {
        assertThat(texts("SELECT\t1\n,\u000B2\f,\r3")).containsExactly("SELECT", "1", ",", "2", ",", "3");
        // A no-break space is not whitespace to MySQL: from U+0080 on, every character is part of a name.
        assertThat(texts("SELECT a\u00A0b")).containsExactly("SELECT", "a\u00A0b");
        assertThat(texts("SELECT\u00A01")).containsExactly("SELECT\u00A01");
        assertThat(texts("SELECT 1\u2003FROM t")).containsExactly("SELECT", "1\u2003FROM", "t");
    }

    /** {@code --} starts a comment only before whitespace, a control character or the end (Vitess's cases). */
    @Test
    void doubleDashNeedsWhitespaceOrTheEnd() throws Exception {
        assertThat(texts("select 0--/**/1")).containsExactly("select", "0", "-", "-", "1");
        assertThat(texts("select 0--/**/")).containsExactly("select", "0", "-", "-");
        assertThat(texts("SELECT 1 --\tx\n+ 2")).containsExactly("SELECT", "1", "+", "2");
        assertThat(texts("SELECT 1 --\u000Bx\n+ 2")).containsExactly("SELECT", "1", "+", "2");
        assertThat(texts("SELECT 1 --\u0001x\n+ 2")).containsExactly("SELECT", "1", "+", "2");
        assertThat(texts("SELECT 1 --\n+ 2")).containsExactly("SELECT", "1", "+", "2");
        assertThat(texts("SELECT 1--")).containsExactly("SELECT", "1");
        assertThat(texts("SELECT 1 --x\n+ 2")).containsExactly("SELECT", "1", "-", "-", "x", "+", "2");
        assertThat(texts("SELECT 1 --'x'")).containsExactly("SELECT", "1", "-", "-", "'x'");
    }

    /** What is not a comment in MySQL, although other SQL dialects and parsers treat it as one. */
    @Test
    void onlyMysqlsCommentsAreComments() throws Exception {
        assertThat(texts("SELECT 1 // x")).containsExactly("SELECT", "1", "/", "/", "x");
        assertThat(texts("SELECT 1 #")).containsExactly("SELECT", "1");
        assertThat(texts("SELECT 1 # x */ 'open")).containsExactly("SELECT", "1");
        // Comments do not nest: the first */ ends one.
        assertThat(texts("SELECT 1 /* a /* b */ c */")).containsExactly("SELECT", "1", "c", "*", "/");
        // The opening /* cannot share its star with the closing */.
        assertThat(texts("SELECT 1 /*/ x */ + 2")).containsExactly("SELECT", "1", "+", "2");
        assertThat(texts("SELECT 1 /**/ + 2")).containsExactly("SELECT", "1", "+", "2");
        // A comment splits a word in two; it never joins two.
        assertThat(texts("SEL/**/ECT 1")).containsExactly("SEL", "ECT", "1");
        // Comment openers inside quotes are text.
        assertThat(texts("SELECT '/*', \"--\", `#`, '*/'")).containsExactly("SELECT", "'/*'", ",", "\"--\"", ",",
                "`#`", ",", "'*/'");
    }

    /**
     * Only {@code /*!} and {@code /*M!} with nothing in between open an executable comment. With a space
     * before the {@code !} it is a plain comment in MySQL, though Druid's firewall read it as a hint
     * (CSNC-2019-022).
     */
    @Test
    void aSpaceBeforeTheBangMakesAPlainComment() throws Exception {
        assertThat(texts("SELECT 1 /* ! INTO OUTFILE '/tmp/x' */")).containsExactly("SELECT", "1");
        assertThat(texts("SELECT 1 /* M! INTO OUTFILE '/tmp/x' */")).containsExactly("SELECT", "1");
        assertThat(texts("SELECT 1 /*M ! INTO OUTFILE '/tmp/x' */")).containsExactly("SELECT", "1");
        assertThat(texts("SELECT 1 /* +MAX_EXECUTION_TIME(1) */")).containsExactly("SELECT", "1");
    }

    /** Executable comments are refused whatever version they name, since some server will run them. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT 1 /*!123 + 1*/",
        "SELECT 1 /*!080400 + 1*/",
        "SELECT 1 /*!99999 DROP TABLE t*/",
        "SELECT 1 /*!999999 + 1*/",
        "SELECT 1 /*!or*/ 1",
        "/*!50000select*/ 1",
        "/*!SELECT*/ 1",
        "SELECT * FROM /*!50000 information_schema*/.tables",
        "SELECT /*!50000 @@version*/",
        "SELECT 1 /*!*/",
        "SELECT 1 /*!",
        "SELECT 1 /*M!100500 + 1*/",
        "SELECT 1 /*m!100500 + 1*/",
        "SELECT 1 /*M!*/",
        "SELECT 1 /* plain */ /*!50000 + 1*/",
        "SELECT 1 /*/",
        "SELECT 1 /*",
        "SELECT 1 /* a /* b */ 'c */",
    })
    void rejectsExecutableAndUnterminatedComments(String sql) {
        assertThatThrownBy(() -> SqlLexer.tokenize(sql, true)).isInstanceOf(SqlRejectedException.class);
    }

    @Test
    void controlCharactersAreFineInsideStrings() throws Exception {
        assertThat(texts("SELECT 'a\tb\nc'")).containsExactly("SELECT", "'a\tb\nc'");
    }
}
