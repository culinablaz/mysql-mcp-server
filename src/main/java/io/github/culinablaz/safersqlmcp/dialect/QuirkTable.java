package io.github.culinablaz.safersqlmcp.dialect;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Which behaviours a server has, by product and version: a static table of version ranges, each with the
 * flags it sets, OR-ed together for a server. Code asks for a flag ({@code quirks.contains(EXPLAIN_TREE)})
 * instead of comparing products or versions itself, so supporting a new version or product means adding rows
 * here and the tests the flags name, not finding every branch.
 *
 * <p>Ranges start at their {@code from} version (inclusive) and end before {@code until} (exclusive).
 *
 * @param <Q> the driver's flag type
 */
public final class QuirkTable<Q extends Enum<Q>> {

    private record Row<Q extends Enum<Q>>(String product, ServerVersion from, ServerVersion until, Set<Q> flags) {
    }

    private final Class<Q> type;
    private final List<Row<Q>> rows;

    private QuirkTable(Class<Q> type, List<Row<Q>> rows) {
        this.type = type;
        this.rows = List.copyOf(rows);
    }

    public static <Q extends Enum<Q>> Builder<Q> builder(Class<Q> type) {
        return new Builder<>(type);
    }

    /** Every flag of every row that matches the server's product and version. */
    public Set<Q> lookup(ServerIdentity server) {
        EnumSet<Q> out = EnumSet.noneOf(type);
        for (Row<Q> row : rows) {
            if (row.product().equals(server.product()) && server.version().atLeast(row.from())
                    && server.version().compareTo(row.until()) < 0) {
                out.addAll(row.flags());
            }
        }
        return out;
    }

    public static final class Builder<Q extends Enum<Q>> {
        private final Class<Q> type;
        private final List<Row<Q>> rows = new ArrayList<>();

        private Builder(Class<Q> type) {
            this.type = type;
        }

        /** {@code flags} for {@code product} from version {@code from} on. */
        @SafeVarargs
        public final Builder<Q> since(String product, ServerVersion from, Q... flags) {
            return range(product, from, ServerVersion.MAX, flags);
        }

        /** {@code flags} for {@code product} from {@code from} up to, but not including, {@code until}. */
        @SafeVarargs
        public final Builder<Q> range(String product, ServerVersion from, ServerVersion until, Q... flags) {
            if (from.compareTo(until) >= 0) {
                throw new IllegalArgumentException("empty range " + from + " - " + until + " for " + product);
            }
            EnumSet<Q> set = EnumSet.noneOf(type);
            set.addAll(List.of(flags));
            rows.add(new Row<>(product, from, until, set));
            return this;
        }

        public QuirkTable<Q> build() {
            return new QuirkTable<>(type, rows);
        }
    }
}
