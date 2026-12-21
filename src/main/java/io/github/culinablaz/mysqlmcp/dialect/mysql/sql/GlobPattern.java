package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

import java.util.regex.Pattern;


/** Case-insensitive glob with {@code *} (any run of characters) and {@code ?} (one character). */
public final class GlobPattern {

    private final String source;
    private final Pattern regex;

    public GlobPattern(String glob) {
        this.source = glob;
        StringBuilder sb = new StringBuilder();
        for (char c : glob.toCharArray()) {
            switch (c) {
                case '*' -> sb.append(".*");
                case '?' -> sb.append('.');
                default -> sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        this.regex = Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);
    }

    public boolean matches(String value) {
        return value != null && regex.matcher(value).matches();
    }

    public boolean matchesEverything() {
        return source.chars().allMatch(c -> c == '*');
    }

    @Override
    public String toString() {
        return source;
    }
}
