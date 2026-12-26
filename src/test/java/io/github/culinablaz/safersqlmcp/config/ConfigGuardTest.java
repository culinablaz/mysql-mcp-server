package io.github.culinablaz.safersqlmcp.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.github.culinablaz.safersqlmcp.TestProfiles;

class ConfigGuardTest {

    private static final String BASE = """
            audit:
              file: /var/log/mcp/audit.jsonl
            connections:
              app:
                description: Shop
                host: db.internal
                port: 3306
                user: reader
                password: file:~/.config/safer-sql-mcp/secrets/app
                access: read-write
                sslMode: required
                schemas: [shop, crm]
                denyTableData: [shop.users]
                maskColumns: [password_hash, api_key]
                maxRows: 200
            """;

    @TempDir
    Path dir;

    private ServerConfig parse(String yaml) throws ConfigException {
        return new ConfigLoader(warning -> { }).parse(yaml, dir.resolve("config.yaml"));
    }

    private ServerConfig edited(String from, String to) throws ConfigException {
        assertThat(BASE).contains(from);
        return parse(BASE.replace(from, to));
    }

    static Stream<Arguments> widening() {
        return Stream.of(
                Arguments.of("host: db.internal", "host: evil.example", "app: connects to another address"),
                Arguments.of("port: 3306", "port: 3307", "app: connects to another address"),
                Arguments.of("host: db.internal\n    port: 3306",
                        "tunnel: \"kubectl -n db port-forward svc/mysql {port}:3306\"", "app: tunnel command changed"),
                Arguments.of("user: reader", "user: root", "app: another user"),
                Arguments.of("secrets/app", "secrets/other", "app: another password reference"),
                Arguments.of("access: read-write", "access: ddl", "app: access read-write -> ddl"),
                Arguments.of("access: read-write", "access: read-write\n    allowCall: true", "app: CALL allowed"),
                Arguments.of("access: read-write", "access: ddl\n    allowDrop: true",
                        "app: access read-write -> ddl | app: DROP and TRUNCATE allowed"),
                Arguments.of("access: read-write", "access: read-write\n    confirmChanges: false",
                        "app: changes no longer wait for approval"),
                Arguments.of("schemas: [shop, crm]", "schemas: [shop, crm, hr]", "app: more databases allowed"),
                Arguments.of("    schemas: [shop, crm]\n", "", "app: more databases allowed"),
                Arguments.of("denyTableData: [shop.users]", "denyTableData: []", "app: rows no longer blocked: shop.users"),
                Arguments.of("maskColumns: [password_hash, api_key]", "maskColumns: [api_key]",
                        "app: no longer masked: password_hash"),
                Arguments.of("sslMode: required", "sslMode: preferred", "app: TLS REQUIRED -> PREFERRED"),
                Arguments.of("sslMode: required", "sslMode: required\n    allowPublicKeyRetrieval: true",
                        "app: public key retrieval allowed"),
                Arguments.of("maxRows: 200", "maxRows: 200\n    queryTimeoutSeconds: 60", "app: query time limit 15 s -> 60 s"),
                Arguments.of("audit:\n", "audit:\n  enabled: false\n", "audit log: turned off"),
                Arguments.of("audit:\n", "audit:\n  logSql: false\n", "audit log: SQL left out"),
                Arguments.of("/var/log/mcp/audit.jsonl", "/tmp/elsewhere.jsonl", "audit log: moved to another file"));
    }

    @ParameterizedTest
    @MethodSource("widening")
    void aChangeThatGivesMoreWaitsAndTheConnectionKeepsItsSettings(String from, String to, String expected)
            throws Exception {
        ServerConfig before = parse(BASE);

        ConfigGuard.Result result = ConfigGuard.check(edited(from, to), before, null);

        assertThat(result.waiting()).containsExactly(expected.split(" \\| "));
        assertThat(result.config().connections().get("app")).isEqualTo(before.connections().get("app"));
        assertThat(result.config().audit()).isEqualTo(before.audit());
        assertThat(result.config().setup()).isEqualTo(before.setup());
    }

    @Test
    void leavingTheWindowNeedsTheUsersConfirmationButChoosingItDoesNot() throws Exception {
        ServerConfig editor = parse("setup:\n  approveIn: editor\n" + BASE);
        ServerConfig window = parse(BASE);
        ServerConfig named = parse("setup:\n  approveIn: window\n" + BASE);

        assertThat(window.setup().approveInEditor()).as("not the dialog by default").isFalse();
        assertThat(ConfigGuard.check(editor, null, null).config().setup().approveInEditor()).as("a first start").isTrue();
        for (ServerConfig from : new ServerConfig[] {window, named}) {
            ConfigGuard.Result result = ConfigGuard.check(editor, from, null);
            assertThat(result.waiting()).containsExactly("approvals: asked in the editor first");
            assertThat(result.config().setup().approveInEditor()).isFalse();
        }
        assertThat(ConfigGuard.check(editor, window, editor).waiting()).as("confirmed before").isEmpty();
        assertThat(ConfigGuard.check(window, editor, editor).waiting()).isEmpty();
        assertThat(ConfigGuard.check(window, editor, editor).config().setup().approveInEditor()).isFalse();
    }

    @Test
    void theCardNeedsTheUsersConfirmationOnlyWhereTheyChoseTheWindow() throws Exception {
        ServerConfig window = parse("setup:\n  approveIn: window\n" + BASE);
        ServerConfig editor = parse("setup:\n  approveIn: editor\n" + BASE);

        for (ServerConfig auto : new ServerConfig[] {parse(BASE), parse("setup:\n  approveIn: auto\n" + BASE)}) {
            ConfigGuard.Result result = ConfigGuard.check(auto, window, null);
            assertThat(result.waiting()).containsExactly("approvals: asked in the chat first");
            assertThat(result.config().setup().approveOnCard()).isFalse();
            assertThat(ConfigGuard.check(auto, auto, null).waiting()).isEmpty();
            assertThat(ConfigGuard.check(auto, editor, null).waiting()).as("stricter than the dialog").isEmpty();
            assertThat(ConfigGuard.check(window, auto, null).waiting()).isEmpty();
        }
    }

    @Test
    void theWindowStaysChosenFromAConfirmedFile() throws Exception {
        String text = "setup:\n  approveIn: editor\n" + BASE;
        ConfigApproval approval = new ConfigApproval(dir.resolve("config.yaml"));
        approval.approve(BASE);

        ConfigGuard.Result result = ConfigGuard.guard(text, parse(text), null, approval);

        assertThat(result.waiting()).containsExactly("approvals: asked in the editor first");
        assertThat(result.config().setup().approveInEditor()).isFalse();
    }

    @Test
    void writesThatSkipApprovalAreNamedWhenAccessIsRaised() throws Exception {
        ServerConfig readOnly = edited("access: read-write", "access: read-only");

        ConfigGuard.Result result = ConfigGuard.check(edited("access: read-write",
                "access: read-write\n    confirmChanges: false"), readOnly, null);

        assertThat(result.waiting()).containsExactly("app: access read-only -> read-write",
                "app: changes no longer wait for approval");
    }

    @Test
    void aHigherRowLimitWaitsWhereChangesRunWithoutAsking() throws Exception {
        String unasked = "access: read-write\n    confirmChanges: false";
        ServerConfig running = edited("access: read-write", unasked);

        ConfigGuard.Result result = ConfigGuard.check(edited("access: read-write", unasked + "\n    maxAffectedRows: 50000"),
                running, null);
        assertThat(result.waiting()).containsExactly("app: row limit for writes 1000 -> 50000");
        assertThat(result.config().connections().get("app")).isEqualTo(running.connections().get("app"));

        // Raised in defaults, it reaches every connection that does not set its own.
        assertThat(ConfigGuard.check(parse("defaults:\n  maxAffectedRows: 50000\n" + BASE.replace("access: read-write",
                unasked)), running, null).waiting()).containsExactly("app: row limit for writes 1000 -> 50000");
        assertThat(ConfigGuard.check(edited("access: read-write", unasked + "\n    maxAffectedRows: 10"), running, null)
                .waiting()).isEmpty();
    }

    @Test
    void switchingTheGrantCheckOffWaitsUnlessAccessRisesToo() throws Exception {
        ServerConfig checked = edited("access: read-write", "access: read-only\n    requireReadOnlyGrants: true");

        assertThat(ConfigGuard.check(edited("access: read-write", "access: read-only"), checked, null).waiting())
                .containsExactly("app: read-only grant check off");
        // Raising access already says more, and the check only applies to read-only connections.
        assertThat(ConfigGuard.check(parse(BASE), checked, null).waiting())
                .containsExactly("app: access read-only -> read-write");
    }

    @Test
    void anotherDatabaseTypeWaits() {
        ConnectionProfile mysql = TestProfiles.builder("app").build();
        ConnectionProfile other = TestProfiles.builder("app").type("postgres").build();

        assertThat(ConfigGuard.widening(mysql, other)).containsExactly("database type mysql -> postgres");
        assertThat(ConfigGuard.widening(mysql, mysql)).isEmpty();
    }

    static Stream<Arguments> narrowing() {
        return Stream.of(
                Arguments.of("description: Shop", "description: The shop"),
                Arguments.of("maxRows: 200", "maxRows: 5000"),
                Arguments.of("maxRows: 200", "maxRows: 200\n    queryTimeoutSeconds: 5"),
                Arguments.of("maxRows: 200", "maxRows: 200\n    maxApprovedQueryTimeoutSeconds: 3600"),
                // The user sees each change's row count before it runs.
                Arguments.of("maxRows: 200", "maxRows: 200\n    maxAffectedRows: 100000"),
                Arguments.of("description: Shop", "privacyReviewed: true"),
                Arguments.of("access: read-write", "access: read-only"),
                Arguments.of("schemas: [shop, crm]", "schemas: [shop]"),
                Arguments.of("denyTableData: [shop.users]", "denyTableData: [shop.users, crm.notes]"),
                Arguments.of("maskColumns: [password_hash, api_key]", "maskColumns: [password_hash, api_key, email]"),
                Arguments.of("maskColumns: [password_hash, api_key]", "maskColumns: [API_KEY, Password_Hash]"),
                Arguments.of("sslMode: required", "sslMode: verify-identity"));
    }

    @ParameterizedTest
    @MethodSource("narrowing")
    void aChangeThatGivesLessOrTheSameApplies(String from, String to) throws Exception {
        ServerConfig next = edited(from, to);

        ConfigGuard.Result result = ConfigGuard.check(next, parse(BASE), null);

        assertThat(result.waiting()).isEmpty();
        assertThat(result.config().connections().get("app")).isEqualTo(next.connections().get("app"));
    }

    @Test
    void aNewConnectionWaitsAndARemovedOneGoes() throws Exception {
        ServerConfig next = parse(BASE.replace("  app:", "  other:"));

        ConfigGuard.Result result = ConfigGuard.check(next, parse(BASE), null);

        assertThat(result.waiting()).containsExactly("other: new connection");
        assertThat(result.config().connections()).isEmpty();
    }

    @Test
    void goingBackToTheConfirmedSettingsApplies() throws Exception {
        // Running with less than the user confirmed (an edit narrowed it); the confirmed settings may come back.
        ServerConfig running = edited("access: read-write", "access: read-only");

        ConfigGuard.Result result = ConfigGuard.check(parse(BASE), running, parse(BASE));

        assertThat(result.waiting()).isEmpty();
        assertThat(result.config().connections().get("app").access()).isEqualTo(AccessLevel.READ_WRITE);
    }

    @Test
    void atStartupTheConfirmedSettingsAreTheMeasure() throws Exception {
        ConfigGuard.Result result = ConfigGuard.check(edited("user: reader", "user: root"), null, parse(BASE));

        assertThat(result.waiting()).containsExactly("app: another user");
        assertThat(result.config().connections().get("app").user()).isEqualTo("reader");
    }

    @Test
    void withNothingToCompareWithEveryConnectionWaits() throws Exception {
        ConfigGuard.Result result = ConfigGuard.check(parse(BASE), null, null);

        assertThat(result.waiting()).containsExactly("app: new connection");
        assertThat(result.config().connections()).isEmpty();
    }

    @Test
    void theConfirmedTextAppliesAsItIs() throws Exception {
        Path config = dir.resolve("config.yaml");
        ConfigApproval approval = new ConfigApproval(config);
        String text = BASE.replace("user: reader", "user: root");
        approval.approve(text);

        ConfigGuard.Result result = ConfigGuard.guard(text, parse(text), parse(BASE), approval);

        assertThat(result.waiting()).isEmpty();
        assertThat(result.config().connections().get("app").user()).isEqualTo("root");
    }

    @Test
    void anEditAfterTheConfirmationIsCheckedAgainstIt() throws Exception {
        Path config = dir.resolve("config.yaml");
        ConfigApproval approval = new ConfigApproval(config);
        approval.approve(BASE);
        String text = BASE.replace("access: read-write", "access: ddl");

        ConfigGuard.Result result = ConfigGuard.guard(text, parse(text), parse(BASE), approval);

        assertThat(result.waiting()).containsExactly("app: access read-write -> ddl");
    }

    @Test
    void theFirstConfigIsTheUsersAndIsRecorded() throws Exception {
        ConfigApproval approval = new ConfigApproval(dir.resolve("config.yaml"));

        assertThat(ConfigGuard.guard(BASE, parse(BASE), null, approval).waiting()).isEmpty();

        assertThat(approval.read()).isEqualTo(BASE);
    }

    /** After a start without a config, or with a confirmed copy that cannot be read. */
    @Test
    void aConfigThatAppearsLaterWaits() throws Exception {
        String text = "setup:\n  approveIn: editor\n" + BASE.replace("audit:\n", "audit:\n  enabled: false\n");
        for (String confirmed : new String[] {"", "not: [yaml"}) {
            ConfigGuard.Result result = ConfigGuard.compare(text, parse(text), null, confirmed);

            assertThat(result.waiting()).containsExactly("app: new connection", "audit log: turned off",
                    "approvals: asked in the editor first");
            assertThat(result.config().connections()).isEmpty();
            assertThat(result.held()).containsExactly("app");
        }
    }

    /** Each widening names the setting it comes from, which the setup page uses to flag a proposal's rows. */
    @ParameterizedTest
    @MethodSource("widening")
    void everyWideningNamesItsSetting(String from, String to, String expected) throws Exception {
        if (expected.startsWith("audit") || expected.startsWith("approvals")) {
            return;
        }
        ConnectionProfile before = parse(BASE).connections().get("app");
        ConnectionProfile after = edited(from, to).connections().get("app");

        assertThat(ConfigGuard.widenings(before, after)).isNotEmpty()
                .allSatisfy(w -> assertThat(ConfigKeys.PROFILE).contains(w.key()));
    }

    /** A new connection is measured against a read-only one at the same address with nothing turned on. */
    @Test
    void aNewConnectionWidensOnlyBeyondTheNarrowestOne() throws Exception {
        String plain = """
                connections:
                  app:
                    host: db.internal
                    user: reader
                    schemas: [shop]
                    denyTableData: [shop.users]
                    maskColumns: [email]
                """;
        assertThat(ConfigGuard.wideningsOfNew(parse(plain).connections().get("app"))).isEmpty();
        assertThat(ConfigGuard.wideningsOfNew(parse(plain + "    sslMode: required\n").connections().get("app")))
                .isEmpty();

        ConnectionProfile wide = parse(plain + "    access: ddl\n    allowDrop: true\n    confirmChanges: false\n"
                + "    sslMode: disabled\n    allowPublicKeyRetrieval: true\n").connections().get("app");
        assertThat(ConfigGuard.wideningsOfNew(wide)).extracting(ConfigGuard.Widening::key).containsExactly(
                ConfigKeys.ACCESS, ConfigKeys.ALLOW_DROP, ConfigKeys.CONFIRM_CHANGES, ConfigKeys.SSL_MODE,
                ConfigKeys.ALLOW_PUBLIC_KEY_RETRIEVAL);
    }
}
