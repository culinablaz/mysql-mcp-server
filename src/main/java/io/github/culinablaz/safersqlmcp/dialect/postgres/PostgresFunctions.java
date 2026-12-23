package io.github.culinablaz.safersqlmcp.dialect.postgres;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.culinablaz.safersqlmcp.dialect.postgres.sql.PostgresClassifier;

/**
 * Finds user-defined functions that can act outside their transaction. PostgreSQL itself refuses a plain write in a
 * read-only transaction, also inside a function, but not a write over a second connection ({@code dblink}), a file
 * written with {@code COPY}, or whatever a function in C or Python does; and a rollback undoes none of these.
 *
 * <p>A function counts as acting when
 * <ul>
 *   <li>it is written in SQL or PL/pgSQL and its body uses {@code EXECUTE} (SQL built as text, which may come from
 *       the caller) or {@code COPY}, or calls a function the policy refuses by name or another acting function;</li>
 *   <li>it is written in any other language and not declared {@code IMMUTABLE};</li>
 *   <li>it comes with an extension, is {@code VOLATILE} and not {@code PARALLEL SAFE}, and the extension is not one
 *       PostgreSQL marks as trusted. That leaves PostGIS, pgcrypto, pg_trgm and the like alone.</li>
 * </ul>
 * Bodies are searched as text, comments included, so this refuses too much rather than too little. What a view, an
 * operator, a cast or a trigger calls is not followed. Covered by {@code PostgresFunctionsIT}.
 */
final class PostgresFunctions {

    /** One function, as far as the rules above need it. {@code language} is {@code null} for an aggregate. */
    record Routine(String name, boolean takesRow, boolean extension, boolean extensionTrusted, String language,
            char volatility, boolean parallelSafe, String body) {
    }

    /** More functions than this behind one call are not followed: the call is refused. */
    private static final int MAX_FOLLOWED = 2_000;

    private static final Pattern RUNS_TEXT = Pattern.compile("(?<![\\p{L}\\p{N}_$])(EXECUTE|COPY)(?![\\p{L}\\p{N}_$])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CALL = Pattern.compile("(?:\"((?:[^\"]|\"\")+)\"|([\\p{L}_][\\p{L}\\p{N}_$]*))\\s*\\(");

    /** Names outside ASCII are compared here instead: the server may fold them in another way. */
    private static final String ROUTINES = """
            SELECT p.proname,
                   coalesce(t.typtype IN ('c', 'p'), false),
                   e.oid IS NOT NULL,
                   CASE WHEN e.oid IS NULL THEN false ELSE EXISTS (
                     SELECT 1 FROM pg_catalog.pg_available_extension_versions v
                     WHERE v.name = e.extname AND v.version = e.extversion AND v.trusted) END,
                   CASE WHEN p.prokind = 'a' THEN NULL ELSE l.lanname END,
                   p.provolatile, p.proparallel = 's',
                   CASE WHEN p.prokind = 'a' THEN (
                     SELECT pg_catalog.concat_ws(' ', a.aggtransfn::text || '()', a.aggfinalfn::text || '()',
                       a.aggcombinefn::text || '()', a.aggmtransfn::text || '()', a.aggminvtransfn::text || '()',
                       a.aggmfinalfn::text || '()')
                     FROM pg_catalog.pg_aggregate a WHERE a.aggfnoid = p.oid)
                   ELSE coalesce(pg_catalog.pg_get_function_sqlbody(p.oid), p.prosrc) END
            FROM pg_catalog.pg_proc p
              JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
              JOIN pg_catalog.pg_language l ON l.oid = p.prolang
              LEFT JOIN pg_catalog.pg_type t ON t.oid = p.proargtypes[0]
              LEFT JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                AND d.objid = p.oid AND d.deptype = 'e'
                AND d.refclassid = 'pg_catalog.pg_extension'::pg_catalog.regclass
              LEFT JOIN pg_catalog.pg_extension e ON e.oid = d.refobjid
            WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
              AND (pg_catalog.lower(p.proname::text) = ANY (?)
                OR pg_catalog.octet_length(p.proname::text) <> pg_catalog.length(p.proname::text))""";

    private final Map<String, List<Routine>> known = new HashMap<>();

    private PostgresFunctions() {
    }

    /**
     * The names that may run an acting function.
     *
     * @param calls names called with parentheses, lower-cased
     * @param attributes names used without them, which call a function when it takes a row ({@code t.f})
     */
    static Set<String> acting(Connection connection, Set<String> calls, Set<String> attributes) throws SQLException {
        PostgresFunctions functions = new PostgresFunctions();
        Set<String> wanted = new HashSet<>(calls);
        wanted.addAll(attributes);
        boolean all = functions.load(connection, wanted);
        Set<String> out = new TreeSet<>();
        for (String name : wanted) {
            for (Routine r : functions.known.getOrDefault(name, List.of())) {
                if ((calls.contains(name) || r.takesRow()) && (!all || functions.acts(r, new HashSet<>()))) {
                    out.add(name);
                }
            }
        }
        return out;
    }

    /** Reads the named functions and those their bodies call; false when there are too many to follow. */
    private boolean load(Connection connection, Set<String> names) throws SQLException {
        Set<String> next = new HashSet<>(names);
        while (!next.isEmpty()) {
            if (known.size() + next.size() > MAX_FOLLOWED) {
                return false;
            }
            next.forEach(n -> known.put(n, new ArrayList<>()));
            Set<String> called = new HashSet<>();
            for (Routine r : read(connection, next)) {
                known.get(r.name()).add(r);
                if (!r.extension()) {
                    called.addAll(calledIn(r.body()));
                }
            }
            called.removeAll(known.keySet());
            next = called;
        }
        return true;
    }

    private static List<Routine> read(Connection connection, Set<String> names) throws SQLException {
        List<Routine> out = new ArrayList<>();
        Array array = connection.createArrayOf("text", names.toArray());
        try (PreparedStatement ps = connection.prepareStatement(ROUTINES)) {
            ps.setArray(1, array);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1).toLowerCase(Locale.ROOT);
                    if (names.contains(name)) {
                        out.add(new Routine(name, rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4),
                                rs.getString(5), rs.getString(6).charAt(0), rs.getBoolean(7), rs.getString(8)));
                    }
                }
            }
        } finally {
            array.free();
        }
        return out;
    }

    private boolean acts(Routine r, Set<Routine> seen) {
        if (!seen.add(r)) {
            return false;
        }
        if (actsItself(r)) {
            return true;
        }
        if (r.extension()) {
            return false;
        }
        for (String name : calledIn(r.body())) {
            for (Routine called : known.getOrDefault(name, List.of())) {
                if (acts(called, seen)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The rules of the class comment for one function, without the functions it calls. */
    static boolean actsItself(Routine r) {
        if (r.extension()) {
            return r.volatility() == 'v' && !r.parallelSafe() && !r.extensionTrusted();
        }
        if (r.language() != null && !r.language().equals("sql") && !r.language().equals("plpgsql")) {
            return r.volatility() != 'i';
        }
        return r.body() == null || RUNS_TEXT.matcher(r.body()).find()
                || calledIn(r.body()).stream().anyMatch(PostgresClassifier::isDenied);
    }

    /** Every name directly before a {@code (} in a function's body, lower-cased. */
    static Set<String> calledIn(String body) {
        Set<String> names = new HashSet<>();
        Matcher m = CALL.matcher(body == null ? "" : body);
        while (m.find()) {
            names.add((m.group(1) != null ? m.group(1).replace("\"\"", "\"") : m.group(2)).toLowerCase(Locale.ROOT));
        }
        return names;
    }
}
