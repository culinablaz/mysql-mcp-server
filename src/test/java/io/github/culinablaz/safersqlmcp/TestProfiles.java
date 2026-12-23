package io.github.culinablaz.safersqlmcp;

import java.util.List;

import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.config.SecretRef;
import io.github.culinablaz.safersqlmcp.config.SslMode;

/** Builds connection profiles for unit tests. */
public final class TestProfiles {

    private TestProfiles() {
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    public static ConnectionProfile readOnly(String name) {
        return builder(name).build();
    }

    public static final class Builder {
        private final String name;
        private String type = "mysql";
        private String host = "127.0.0.1";
        private int port = 3306;
        private String tunnel;
        private String database = "app";
        private String user = "tester";
        private SecretRef password = new SecretRef.None();
        private AccessLevel access = AccessLevel.READ_ONLY;
        private boolean allowDrop;
        private boolean allowCall;
        private boolean confirmChanges;
        private boolean requireReadOnlyGrants;
        private List<String> schemas = List.of();
        private List<String> denyTableData = List.of();
        private List<String> maskColumns = List.of();
        private boolean privacyReviewed;
        private Limits limits = Limits.BUILT_IN;

        private Builder(String name) {
            this.name = name;
        }

        public Builder host(String host, int port) {
            this.host = host;
            this.port = port;
            return this;
        }

        /** Connects through {@code command} instead of {@code host}/{@code port}. */
        public Builder tunnel(String command) {
            this.tunnel = command;
            this.host = "127.0.0.1";
            this.port = 0;
            return this;
        }

        public Builder type(String type) {
            this.type = type;
            return this;
        }

        public Builder database(String database) {
            this.database = database;
            return this;
        }

        public Builder user(String user, String password) {
            this.user = user;
            this.password = password == null ? new SecretRef.None() : new SecretRef.Plain(password);
            return this;
        }

        public Builder access(AccessLevel access) {
            this.access = access;
            return this;
        }

        public Builder allowDrop(boolean allowDrop) {
            this.allowDrop = allowDrop;
            return this;
        }

        public Builder allowCall(boolean allowCall) {
            this.allowCall = allowCall;
            return this;
        }

        public Builder confirmChanges(boolean confirm) {
            this.confirmChanges = confirm;
            return this;
        }

        public Builder requireReadOnlyGrants(boolean require) {
            this.requireReadOnlyGrants = require;
            return this;
        }

        public Builder privacyReviewed(boolean reviewed) {
            this.privacyReviewed = reviewed;
            return this;
        }

        public Builder schemas(String... schemas) {
            this.schemas = List.of(schemas);
            return this;
        }


        public Builder denyTableData(String... patterns) {
            this.denyTableData = List.of(patterns);
            return this;
        }

        public Builder maskColumns(String... patterns) {
            this.maskColumns = List.of(patterns);
            return this;
        }

        public Builder limits(Limits limits) {
            this.limits = limits;
            return this;
        }

        public ConnectionProfile build() {
            return new ConnectionProfile(name, "test profile " + name, type, host, port, tunnel, database, user, password, access,
                    allowDrop, allowCall, confirmChanges, SslMode.PREFERRED, true, requireReadOnlyGrants, schemas,
                    denyTableData, maskColumns, privacyReviewed, limits, 2, 5);
        }
    }
}
