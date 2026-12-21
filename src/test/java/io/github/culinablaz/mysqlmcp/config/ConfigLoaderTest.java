package io.github.culinablaz.mysqlmcp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigLoaderTest {

    private final List<String> warnings = new ArrayList<>();
    private final ConfigLoader loader = new ConfigLoader(warnings::add);

    private static final String PLAN_EXAMPLE = """
            defaults:
              maxRows: 200              # hard cap per call; a tool call may ask for fewer
              maxCellChars: 1000
              maxResponseKb: 64
              queryTimeoutSeconds: 15
              lockWaitTimeoutSeconds: 5
            audit:
              file: ~/.local/state/mysql-mcp-server/audit.jsonl
              logSql: true
            connections:
              local:
                description: Local dev database (docker)
                host: 127.0.0.1
                port: 3306
                database: app
                user: app_dev
                password: "${env:MYSQL_LOCAL_PASSWORD}"
                access: ddl              # read-only | read-write | ddl
                allowDrop: false
              staging:
                description: Staging replica, read only
                host: staging-mysql.internal
                database: orders
                user: mcp_ro
                password: "cmd:security find-generic-password -s mysql-mcp-staging -w"
                access: read-only
                sslMode: VERIFY_IDENTITY
                requireReadOnlyGrants: true
                schemas: [orders, catalog]
                denyTableData: [orders.payment_methods, "*.integration_tokens"]
                maskColumns: ["*password*", "*token*", "email"]
            """;

    @Test
    void parsesTheExampleFromTheBuildPlan() throws Exception {
        ServerConfig config = loader.parse(PLAN_EXAMPLE, Path.of("config.yaml"));

        assertThat(config.defaults()).isEqualTo(new Limits(200, 1000, 64, 15, 5, 1000));
        assertThat(config.audit().logSql()).isTrue();
        assertThat(config.audit().file()).isEqualTo(
                Path.of(System.getProperty("user.home"), ".local/state/mysql-mcp-server/audit.jsonl"));
        assertThat(config.connections()).containsOnlyKeys("local", "staging");

        ConnectionProfile local = config.connections().get("local");
        assertThat(local.access()).isEqualTo(AccessLevel.DDL);
        assertThat(local.password()).isEqualTo(new SecretRef.Env("MYSQL_LOCAL_PASSWORD"));
        assertThat(local.sslMode()).isEqualTo(SslMode.PREFERRED);
        assertThat(local.poolSize()).isEqualTo(2);

        ConnectionProfile staging = config.connections().get("staging");
        assertThat(staging.port()).isEqualTo(3306);
        assertThat(staging.access()).isEqualTo(AccessLevel.READ_ONLY);
        assertThat(staging.password()).isEqualTo(
                new SecretRef.Command("security find-generic-password -s mysql-mcp-staging -w"));
        assertThat(staging.sslMode()).isEqualTo(SslMode.VERIFY_IDENTITY);
        assertThat(staging.requireReadOnlyGrants()).isTrue();
        assertThat(staging.schemas()).containsExactly("orders", "catalog");
        assertThat(staging.denyTableData()).containsExactly("orders.payment_methods", "*.integration_tokens");
        assertThat(config.connections().get("local").denyTableData()).isEmpty();
        // Only the profile's own masks: what to mask comes from the agent's privacy review, not a built-in list.
        assertThat(staging.maskColumns()).containsExactly("*password*", "*token*", "email");
        assertThat(config.connections().get("local").maskColumns()).isEmpty();
        assertThat(warnings).isEmpty();
    }

    @Test
    void denyTablesIsReadAsDenyTableDataWithAWarning() throws Exception {
        ServerConfig config = loader.parse("""
                connections:
                  a:
                    host: h
                    user: u
                    denyTables: ["*.integration_tokens", "ORDERS.payment_methods"]
                    denyTableData: [orders.payment_methods]
                """, Path.of("config.yaml"));

        assertThat(config.connections().get("a").denyTableData())
                .containsExactly("orders.payment_methods", "*.integration_tokens");
        assertThat(warnings).singleElement().asString()
                .contains("connections.a.denyTables", "structure is visible", "Rename it to denyTableData");
    }

    @Test
    void masksAreColumnNamesNotTableColumns() {
        assertError("""
                connections:
                  a:
                    host: h
                    user: u
                    maskColumns: [email, app_config.cfg_val]
                """, "connections.a.maskColumns: 'app_config.cfg_val' names a table, but masks match column names in "
                + "every table. Write cfg_val, or block the table's rows with denyTableData.");
    }

    @Test
    void aTunnelReplacesHostAndPort() throws Exception {
        ServerConfig config = loader.parse("""
                connections:
                  k8s:
                    tunnel: "  kubectl port-forward -n db svc/mysql {port}:3306 "
                    user: u
                    sslMode: VERIFY_IDENTITY
                  direct:
                    host: h
                    user: u
                """, Path.of("config.yaml"));

        ConnectionProfile k8s = config.connections().get("k8s");
        assertThat(k8s.hasTunnel()).isTrue();
        assertThat(k8s.tunnel()).isEqualTo("kubectl port-forward -n db svc/mysql {port}:3306");
        assertThat(k8s.host()).isEqualTo("127.0.0.1");
        assertThat(config.connections().get("direct").hasTunnel()).isFalse();
        assertThat(warnings).singleElement().asString().contains("connections.k8s.sslMode", "VERIFY_CA");
    }

    @Test
    void aTunnelNeedsItsPortAndNoHost() {
        assertError("""
                connections:
                  a:
                    tunnel: kubectl port-forward svc/mysql 3306:3306
                    user: u
                """, "connections.a.tunnel: put {port} in the tunnel command");
        assertError("""
                connections:
                  a:
                    tunnel: kubectl port-forward svc/mysql {port}:3306
                    host: db
                    user: u
                """, "leave host and port out when tunnel is set");
        assertError("""
                connections:
                  a:
                    tunnel: kubectl port-forward svc/mysql {port}:3306
                    port: 3307
                    user: u
                """, "leave host and port out when tunnel is set");
    }

    @Test
    void aPostgresConnectionIsReadOnlyForNow() throws Exception {
        ServerConfig config = loader.parse("""
                connections:
                  pg:
                    type: postgres
                    host: db
                    user: u
                    database: app
                    schemas: [sales, public]
                """, Path.of("config.yaml"));
        assertThat(config.connections().get("pg").database()).isEqualTo("app");
        assertError("""
                connections:
                  pg:
                    type: postgresql
                    host: db
                    user: u
                """, "connections.pg: a postgres connection needs database");
        assertError("""
                connections:
                  pg:
                    type: postgres
                    host: db
                    user: u
                    database: app
                    access: read-write
                """, "connections.pg: postgres connections are read-only for now");
        assertError("""
                connections:
                  pg:
                    type: postgres
                    host: db
                    user: u
                    database: app
                    maskColumns: ["*password*"]
                """, "maskColumns is not supported on postgres connections yet");
    }

    @Test
    void theOldMaskSecretsKeyLoadsWithAWarning() throws Exception {
        ServerConfig config = loader.parse("""
                connections:
                  a:
                    host: h
                    user: u
                    maskSecrets: true
                    maskColumns: [email]
                  b:
                    host: h
                    user: u
                """, Path.of("config.yaml"));

        assertThat(config.connections().get("a").maskColumns()).containsExactly("email");
        assertThat(config.connections().get("b").maskColumns()).isEmpty();
        assertThat(warnings).singleElement().asString().contains("connections.a.maskSecrets is no longer used",
                "review_privacy");
    }

    @Test
    void profileLimitsOverrideDefaults() throws Exception {
        ServerConfig config = loader.parse("""
                defaults: {maxRows: 100, queryTimeoutSeconds: 30}
                connections:
                  a: {host: db, user: u, maxRows: 20}
                """, Path.of("c.yaml"));
        Limits limits = config.connections().get("a").limits();
        assertThat(limits.maxRows()).isEqualTo(20);
        assertThat(limits.queryTimeoutSeconds()).isEqualTo(30);
        assertThat(limits.maxCellChars()).isEqualTo(Limits.BUILT_IN.maxCellChars());
    }

    @Test
    void theLongestApprovedRunIsALimit() throws Exception {
        ServerConfig config = loader.parse("""
                defaults: {maxApprovedQueryTimeoutSeconds: 600}
                connections:
                  a: {host: db, user: u}
                  b: {host: db, user: u, maxApprovedQueryTimeoutSeconds: 0}
                  c: {host: db, user: u, queryTimeoutSeconds: 900}
                """, Path.of("c.yaml"));
        Limits a = config.connections().get("a").limits();
        assertThat(a.maxApprovedQueryTimeoutSeconds()).isEqualTo(600);
        assertThat(a.asksBeforeLongerRuns()).isTrue();
        assertThat(a.longestQuerySeconds()).isEqualTo(600);
        assertThat(a.withQueryTimeout(600).queryTimeoutSeconds()).isEqualTo(600);
        assertThat(config.connections().get("b").limits().asksBeforeLongerRuns()).isFalse();
        assertThat(config.connections().get("c").limits().asksBeforeLongerRuns()).isFalse();
        assertThat(Limits.BUILT_IN.maxApprovedQueryTimeoutSeconds()).isEqualTo(300);
    }

    @Test
    void plainTextPasswordIsAllowedWithAWarning() throws Exception {
        ServerConfig config = loader.parse("connections: {a: {host: db, user: u, password: hunter2}}", Path.of("c"));
        assertThat(config.connections().get("a").password()).isEqualTo(new SecretRef.Plain("hunter2"));
        assertThat(config.connections().get("a").password().toString()).doesNotContain("hunter2");
        assertThat(warnings).singleElement().asString().contains("plain text");
    }

    @Test
    void unknownKeysAreErrorsSoTyposCannotDisableChecks() {
        assertThatThrownBy(() -> loader.parse("""
                connections:
                  a: {host: db, user: u, requireReadOnlyGrant: true}
                """, Path.of("c")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("unknown key 'requireReadOnlyGrant'");
    }

    @Test
    void readOnlyConnectionsOnlyWarnAboutAccountsThatCanWriteByDefault() throws Exception {
        ServerConfig config = loader.parse("""
                connections:
                  ro: {host: db, user: u}
                  on: {host: db, user: u, requireReadOnlyGrants: true}
                  rw: {host: db, user: u, access: read-write}
                """, Path.of("c"));
        assertThat(config.connections().get("ro").requireReadOnlyGrants()).isFalse();
        assertThat(config.connections().get("on").requireReadOnlyGrants()).isTrue();
        assertThat(config.connections().get("rw").requireReadOnlyGrants()).isFalse();
    }

    @Test
    void theDatabaseTypeIsMysqlUnlessTheConfigNamesAnother() throws Exception {
        ServerConfig config = loader.parse("""
                connections:
                  plain: {host: db, user: u}
                  named: {host: db, user: u, type: MySQL}
                  maria: {host: db, user: u, type: mariadb}
                """, Path.of("c"));
        assertThat(config.connections().values()).extracting(ConnectionProfile::type)
                .containsOnly("mysql");
        assertThat(config.connections().get("maria").port()).isEqualTo(3306);
        assertError("connections: {a: {host: db, user: u, type: oracle}}",
                "connections.a.type 'oracle' is not a database this server supports; use one of mariadb, mysql");
    }

    @Test
    void validatesValuesAndCombinations() {
        assertError("connections: {a: {host: db}}", "connections.a.user is required");
        assertError("connections: {a: {user: u}}", "connections.a.host is required");
        assertError("connections: {a: {host: db, user: u, port: 70000}}", "between 1 and 65535");
        assertError("connections: {a: {host: db, user: u, access: admin}}", "must be one of");
        assertError("connections: {a: {host: db, user: u, allowDrop: true}}", "allowDrop needs access: ddl");
        assertError("connections: {a: {host: db, user: u, access: read-only, allowCall: true}}", "allowCall needs");
        assertError("connections: {a: {host: db, user: u, access: ddl, requireReadOnlyGrants: true}}",
                "only applies to access: read-only");
        assertError("connections: {a: {host: db, user: u, database: x, schemas: [y]}}", "must be one of its schemas");
        assertError("connections: {a: {host: 'db/x?allowMultiQueries=true', user: u}}", "host must be a host name");
        assertError("connections: {a: {host: db, user: u, sslMode: sometimes}}", "must be one of DISABLED");
        assertError("connections: {a: {host: db, user: u, password: '${env:}'}}", "${env:NAME}");
        assertError("connections: {'bad name': {host: db, user: u}}", "connection names");
        assertError("defaults: {maxRows: 0}\nconnections: {a: {host: db, user: u}}", "between 1 and 10000");
        assertError("connections: {a: {host: db, user: u}}\nconnections: {b: {host: db, user: u}}", "not valid YAML");
        assertError("setup: {agentProposal: true}", "unknown key 'agentProposal'");
        assertError("connections: {a: {host: db, user: u, denyTableData: [a.b.c]}}",
                "connections.a.denyTableData: 'a.b.c' should look like schema.table");
        assertError("setup: {agentProposals: yes please}", "agentProposals");
        assertError("setup: {approveIn: browser}", "approveIn");
    }

    @Test
    void aConfigWithoutConnectionsIsValidUntilTheFirstOneIsAdded() throws Exception {
        for (String yaml : new String[] {"", "connections: {}", "audit: {enabled: false}"}) {
            ServerConfig config = loader.parse(yaml, Path.of("config.yaml"));
            assertThat(config.connections()).as(yaml).isEmpty();
            assertThat(config.setup().agentProposals()).as("on by default: " + yaml).isTrue();
        }
        assertThat(loader.parse("setup: {agentProposals: false}", Path.of("c")).setup().agentProposals()).isFalse();
        assertThat(ServerConfig.empty(Path.of("c")).setup().agentProposals()).isTrue();
        assertThat(ServerConfig.empty(Path.of("c")).setup().approveInEditor()).as("the editor by default").isTrue();
        assertThat(loader.parse("setup: {agentProposals: false}", Path.of("c")).setup().approveInEditor()).isTrue();
        assertThat(loader.parse("setup: {approveIn: editor}", Path.of("c")).setup().approveInEditor()).isTrue();
        assertThat(loader.parse("setup: {approveIn: window}", Path.of("c")).setup().approveInEditor()).isFalse();
    }

    @Test
    void changesWaitForTheUserUnlessTurnedOff() throws Exception {
        ServerConfig config = loader.parse("""
                connections:
                  r: {host: db, user: u}
                  w: {host: db, user: u, access: read-write}
                  d: {host: db, user: u, access: ddl}
                  off: {host: db, user: u, access: read-write, confirmChanges: false}
                """, Path.of("c"));
        assertThat(config.connections().get("r").confirmChanges()).isFalse();
        assertThat(config.connections().get("w").confirmChanges()).isTrue();
        assertThat(config.connections().get("d").confirmChanges()).isTrue();
        assertThat(config.connections().get("off").confirmChanges()).isFalse();
        assertError("connections: {a: {host: db, user: u, access: read-write, confirmChanges: maybe}}",
                "confirmChanges");
    }

    @Test
    void acceptsIpv6AndAllAccessLevels() throws Exception {
        ServerConfig config = loader.parse("""
                connections:
                  a: {host: '::1', user: u, access: read-write, allowCall: true}
                  b: {host: '[fe80::1]', user: u, access: ddl, allowDrop: true}
                """, Path.of("c"));
        assertThat(config.anyAllowsWrites()).isTrue();
        assertThat(config.anyAllowsDdl()).isTrue();
    }

    @Test
    void warnsWhenTheConfigFileIsReadableByOthers(@TempDir Path dir) throws IOException, ConfigException {
        Path file = dir.resolve("config.yaml");
        Files.writeString(file, "connections: {a: {host: db, user: u}}");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        loader.load(file);
        assertThat(warnings).anyMatch(w -> w.contains("can be read by other users") && w.contains("chmod 600"));

        warnings.clear();
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        loader.load(file);
        assertThat(warnings).isEmpty();
    }

    @Test
    void missingFileHasAHelpfulMessage(@TempDir Path dir) {
        assertThatThrownBy(() -> loader.load(dir.resolve("nope.yaml")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("config file not found")
                .hasMessageContaining("--config");
    }

    private void assertError(String yaml, String message) {
        assertThatThrownBy(() -> loader.parse(yaml, Path.of("c.yaml")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining(message);
    }
}
