# CLAUDE.md

MCP server (Java 25, MCP Java SDK 2.1, no framework) that gives MCP clients guarded access to MySQL 8.0/8.4
and MariaDB 10.11/11.4, and PostgreSQL 15+.
README.md is the project's front page: what it is, quick start, links. The details live in `docs/`:
`security.md` (the layers and design choices), `configuration.md`, `setup.md` (setup page and editors) and
`tools.md`. When a change alters behaviour a user can see, update the doc that describes it.

## Build and test

`./mvnw` is the Maven wrapper (it downloads Maven 3.9); plain `mvn` works the same. A change a user can see
also gets a line under *Unreleased* in `CHANGELOG.md`.

While working, run only the tests for what you changed:

```bash
mvn -q test -Dtest='UiApiTest,ConfigGuardTest'
mvn -q verify -Dtest=none -Dit.test=StdioEndToEndIT
```

Before pushing, run everything once:

```bash
mvn -q verify
```

Unit tests (`*Test`) need nothing and take seconds (`ConnectionFormScriptTest` runs the setup page's
`connection.js` in Node and skips itself without it). Integration tests (`*IT`) start MySQL 8.4 and MariaDB 11.4
(and PostgreSQL 19 for `Postgres*IT`) side by side with Testcontainers and skip themselves without Docker; `StdioEndToEndIT` runs the shaded jar, so
run ITs through `verify`, not `test`. CI runs them on every pull request, and on `main`, against all four servers (MySQL 8.0 and 8.4,
MariaDB 10.11 and 11.4) and PostgreSQL 15 and 19, so there is no need to run those locally: push the branch and read the CI result. Pick
images with `-Dit.mysql.images=mysql:8.0,mariadb:10.11` and `-Dit.postgres.images=postgres:15`; skip integration tests with `-DskipITs`.

Test classes run side by side (JUnit parallel execution, `junit.parallel` in `pom.xml`); a class's methods run one
after another. Integration test classes share one container per server, so a class that creates, drops or changes
something another class also touches takes a `@ResourceLock` on it (`WritePathIT` and `ChangeApprovalIT` on
`app.w_items`), and a table it creates in `app` goes on the list `ReadPathIT.snapshot` leaves out. A test that
mostly waits on each server in turn can run its servers at once with `@Execution(CONCURRENT)`.

## Releasing

Push a tag `vMAJOR.MINOR.PATCH` from `main`. `.github/workflows/release.yml` sets that version, runs the full
suite on all four servers, builds the bundles (`bundles.yml`), publishes them with the plain jar and `.sha256`
files as a GitHub release, and writes the formula in `culinablaz/homebrew-tap` (needs the `HOMEBREW_TAP_TOKEN`
secret).

A bundle is what users install: the jar, a launcher (`src/bundle/bin`) and a Java runtime cut down with `jlink`,
one per system (macOS and Linux on arm64 and x64, Windows x64), so nobody needs Java.
`./mvnw -Pbundle package -DskipTests` builds all five on one machine (Linux or macOS, with a Temurin JDK): it
downloads each system's Java modules from the matching Temurin release and links against those. Keep it that
way; do not add a build job per system. The runtime holds only the modules in `bundle.modules` (`pom.xml`): code
that needs another JDK module must add it there. `bundles.yml` runs the end-to-end tests on the Linux bundle's
runtime, which catches a missing one; it runs on a release, on pull requests that touch the packaging, and by
hand, so run it by hand after adding a driver or library. It installs the Linux bundle with Homebrew before
anything is published; the same check on a Mac (`macos.yml`) runs beside publishing, because GitHub sometimes has no
Mac free. Keep publishing independent of it. The Homebrew formula is `src/bundle/homebrew/safer-sql-mcp.rb`, filled in by
`./mvnw -Pbundle antrun:run@formula`; edit it here, never in the tap. It has no dependencies; keep it that way.

The launcher sets `SAFER_SQL_MCP_LAUNCHER` to its own path (Homebrew's to the stable one in its `bin`); `ClientSetup`
then writes that command into editors instead of `java -jar`, so `brew upgrade` never leaves an editor pointing at
a deleted path.

## Layout

| Package | Holds |
| --- | --- |
| `app` | `Main`, CLI flags, `LiveConfig` (applies config file changes to the running server) |
| `config` | Config model, YAML loader and validation, secret resolvers, file permission checks |
| `dialect` | The driver interface (`DialectDriver`, bound to a probed server as `ServerDialect`), `Catalog` (the SQL behind `describe_table`, `search_objects` and previews), `QuirkTable`, `GrantReport`, and `Dialects`, which finds drivers through `META-INF/services` by the config's `type` |
| `dialect.mysql` | The MySQL and MariaDB driver: JDBC URL and forced Connector/J settings, version probe, `MySqlQuirk` table, session guard, grant check, catalog, EXPLAIN syntax, the write path's engine check and `sql_safe_updates` retry, error codes |
| `dialect.mysql.sql` | The MySQL driver's `SqlEngine` (`MySqlEngine`): MySQL-faithful lexer, statement classifier (lexer, and JSqlParser for writes and DDL), table scan, masked columns, preview shapes |
| `dialect.postgres` | The PostgreSQL driver: forced PgJDBC settings, session reset, `PostgresQuirk`, grant check, catalog, EXPLAIN, foreign-table check, generated keys, functions that act outside their transaction (`PostgresFunctions`); `dialect.postgres.sql` holds its `SqlEngine` (PostgreSQL lexer, classifier, function deny-list, preview shapes) |
| `sql` | What every database shares: `SqlPolicy` (a profile's rules on top of a driver's `SqlEngine`), `Classification`, `TableRef`, `StatementKind`, `Tier`, `ChangeShape`; `sql.token` holds the token types, `TableScan`, `FunctionCalls` and `MaskedColumns` (with each driver's `MaskedColumns.Rules`) that both drivers' lexers feed |
| `db` | Connection registry, HikariCP pools, tunnels, error scrubbing |
| `exec` | Query executor (transaction wrappers, limits), value formatting, write previews |
| `tools` | One class per MCP tool, with its schemas |
| `approval` | What the agent may ask of the user, shared by `tools`, `mcp` and `ui` so that `ui` never depends on `tools`: `SetupHost` (the setup page as the agent reaches it), `ChangeDetails` (what the approval window says about a change), `ApprovalCard` (the question in the chat) and `CardEditors` (which editors get it), `PrivacyReview`, `InvalidArgumentException` |
| `audit` | JSON-lines audit writer |
| `mcp` | SDK wiring for the 2025-11-25 stdio server |
| `ui` | Setup page (`setup`, or no command in a terminal, or inside the MCP server via `SetupService`): loopback-only HTTP server, config editing, test connection, agent proposals. The page uses Web Awesome components, Font Awesome icons and the IBM Plex fonts vendored under `src/main/resources/ui/wa`, `ui/icons` and `ui/fonts`; regenerate them with `scripts/vendor-webawesome.mjs`, never load them from a CDN |
| `ui.editors` | `ClientSetup`: writes the server into editors (Claude Code, Cursor, VS Code, Copilot CLI, Codex, Claude Desktop) |

## Database drivers

Everything that depends on which database answered goes through the connection's driver, so another database
is a new driver, not branches through the code. A connection's `type` (default `mysql`; `mariadb` is an alias)
picks a `DialectDriver`; on first connect the driver identifies the server (product and version) and `attach`
binds it as a `ServerDialect`, with the flags its quirk table sets for that version. Keep to these:

- Code outside a driver never compares product names or versions. A behaviour that differs gets a quirk flag
  and a table row, and the flag's Javadoc names its tests.
- Quirk rows only add flags; a server's flags are every matching row's. Deny-lists in a driver are additive and
  allow-lists intersect, so a related product never inherits a looser default.
- Every driver ships in the jar and is listed in `META-INF/services`; there are no third-party drivers.
- A changed `type` counts as widening in `ConfigGuard`.
- A driver supplies the SQL reading (`SqlEngine`) and the catalog SQL (`Catalog`); `SqlPolicy` and the tools stay
  the same for every database, and the catalog's queries name their result columns as `Catalog` documents.

## Rules every change must keep

- **stdout belongs to the protocol.** Never write to `System.out` (Main redirects it to stderr, but do not rely on
  that). Log through SLF4J; logs go to stderr. `StdioEndToEndIT` fails if stdout carries anything but JSON-RPC.
- **Every new statement type or SQL rule comes with tests** in `StatementPolicyCorpusTest` (accepted and rejected
  cases), and in `ReadPathIT`/`WritePathIT` when it touches the database. `ServerOracleIT` runs every accepted
  read and write of that corpus, and mutants of them, on the real servers and compares the policy's reading with
  the server's own (statement kind and digest); a lexer rule gets a probe there (`LEXER_PROBES`). For PostgreSQL
  the same goes for `PostgresPolicyCorpusTest`, `PostgresReadIT`/`PostgresWriteIT` and `PostgresOracleIT` (plan,
  tables and query identifier). Changes to `schemas`/`denyTableData`
  handling come with cases in `DataReachTest`; changes to masked columns (`MaskedColumns`) with cases in
  `StatementPolicyCorpusTest`.
- **`TableScan` finds a read's tables on its own.** No parser backs it up, so a table it misses is one that
  `schemas` and `denyTableData` do not see. When in doubt whether a word ends a FROM list, let the list go on: a
  name too many only refuses more. Every new spelling gets a case in `DataReachTest` or
  `PostgresPolicyCorpusTest`, and one the servers check in `ReadPathIT` or `PostgresOracleIT`. For writes and DDL the
  table names are the union of JSqlParser's finder and `TableScan`.
- **Masked columns are never read.** `MaskedColumns` lets a statement name a masked column only as the column a
  write sets, and `*` only in the outermost `SELECT`. Do not loosen it to make a statement pass.
- **Fail closed.** If the lexer cannot read a statement, reject it. For writes and DDL JSqlParser must read it too, and
  agree. Reads skip JSqlParser: they run read-only and roll back, and it refused valid SQL without catching anything.
- **The lexer follows MySQL, not JSqlParser.** Comments, quotes and escapes are decided by `SqlLexer`; JSqlParser
  only ever sees comment-free SQL with string literals replaced by placeholders.
- **No secrets or connection details in tool output.** Host, port, user, password and JDBC URL never appear in
  results or error messages; scrub driver messages with `ErrorMessages`.
- **The server builds the JDBC URL.** Driver safety settings live in the driver's `forcedProperties` (`MySqlDriver`) and are
  never taken from the config.
- **Every pooled connection is reset on borrow** (`ServerDialect.resetSession`, `SessionGuard` for MySQL), and reads always roll back.
- **Writes need rollback.** Do not loosen the non-transactional engine check: dry runs and the affected-row limit
  depend on it.
- **Both servers.** Anything that touches server-specific SQL (session variables, EXPLAIN, information_schema
  columns, grants) asks a `MySqlQuirk` flag, never the product name or version, and is covered by the integration
  tests on MySQL and MariaDB. A flag's Javadoc names the tests that cover it.
- **The setup UI stays local and private.** It binds to 127.0.0.1 only; every API call needs the session
  token from the one-time link; Host, Origin and JSON content type are checked; no response ever contains a
  password; page text is set with `textContent` only (the CSP forbids inline code). `UiServerTest` covers this.
- **The agent never gets the setup page's link** (nor the launch code, nor the session token): `SetupService` hands
  it to the browser only, and never logs it. Otherwise the agent could approve its own proposals.
- **A saved password only goes to the address it was saved for.** When host, port or user change, saving and testing
  need the password typed again (`ProfileForm.addressChanged`). Do not add a way around this for proposals.
- **Config edits made outside the setup page never widen access unseen.** `ConfigGuard` decides what of a file
  the user did not confirm may run; only the setup page confirms (`ConfigApproval`, a plain copy
  of the confirmed text: it catches ordinary edits, not forgery, so do not add signatures or claim more in the docs). A new setting that can give
  the agent more goes into `ConfigGuard.widenings`, with cases in `ConfigGuardTest`. That one rule also flags
  the agent's proposals (`ProposalReview`); do not write a second one. Config keys live in `ConfigKeys`.
- **Proposals never carry secrets or access beyond the form's fields** (`ProposeConnectionTool`, `ConfigKeys.PROPOSABLE`, `UiApi.propose`).
  Changes that widen access are flagged and need the user's confirmation. A proposed tunnel must pass
  `TunnelCommand.checkSuggested`, is always flagged, and runs (Test or Save) only after the user's tick.
- **The privacy review never reads rows.** `PrivacyReview` steps use names, types and comments only; its findings
  come back as a proposal the user approves.
- **Tunnel output never reaches the agent.** It can name hosts and pods: it goes to the log and the setup page only.
- **A change that waits for approval never runs unseen.** With `confirmChanges`, nothing runs without the user's
  answer (the card in the chat for `CardEditors` only, the editor's dialog through MCP elicitation, the setup window whenever the editor gives no answer a
  person could have given, else refuse; `UserApprovalTest`). Do not count an editor's answer that comes within
  `UserApproval.TOO_FAST`. A change the agent stopped waiting for (cancelled call,
  timeout) is withdrawn and cannot be approved late, and an approved write rolls back if its row count differs from
  the one the user saw. The agent never gets the approval link; proposals cannot turn `confirmChanges` off.
- **One copy of every result, as JSON text.** Tools return `AbstractTool.success` (or `data`, which leads with the
  data notice) and declare no output schema. Clients show the model either the text or `structuredContent`, never
  both, so a second copy only costs size. Anything the agent must read goes in that JSON (`message`, `note`).
- Keep tool descriptions short: `StdioEndToEndIT` caps the `tools/list` size (about 2k tokens).
- **The tool list does not depend on the connections.** Every database tool is always registered and
  `connection` is a plain name checked at call time, never an enum: Cursor and others never reread the list
  during a session, so anything that appears later stays out of reach (`Tools`).

## Git attribution

- No Claude attribution in commits or pull requests.
- No `Co-Authored-By: Claude` trailer, no `Claude-Session` trailer and no session link in commit messages.
- No "Generated with Claude Code" line in PR descriptions or PR comments.
- Commits are authored and committed by culinablaz. Before committing, set this repo's `git config user.name` to `Blaž Čulina` and `user.email` to his GitHub noreply address `114929262+culinablaz@users.noreply.github.com` (this repo is public), never Claude's.
