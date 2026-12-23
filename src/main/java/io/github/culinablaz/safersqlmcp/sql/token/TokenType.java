package io.github.culinablaz.safersqlmcp.sql.token;

/** Token kinds produced by a driver's lexer. Comments and whitespace are not tokens. */
public enum TokenType {
    /** Unquoted identifier or keyword. */
    WORD,
    /** {@code `identifier`} in MySQL, {@code "identifier"} in PostgreSQL. */
    QUOTED_IDENT,
    /** {@code 'text'} or {@code N'text'}. */
    STRING,
    /** MySQL's {@code "text"}: a string by default, an identifier under ANSI_QUOTES. */
    DQ_STRING,
    /** {@code X'0F'} or {@code B'101'}. */
    HEX_BIT_LITERAL,
    NUMBER,
    /** {@code @name}, {@code @'name'}, {@code @`name`}. */
    USER_VAR,
    /** {@code @@name}, {@code @@session.name}. */
    SYSTEM_VAR,
    OPERATOR,
    LPAREN,
    RPAREN,
    COMMA,
    DOT,
    SEMICOLON,
    /** Any other single character, such as {@code {} or {@code ?}. */
    OTHER
}
