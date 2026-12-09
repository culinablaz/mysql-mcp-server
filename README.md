# mysql-mcp-server

An MCP server, packaged as one Java jar, that gives MCP clients (Cursor, Claude Code, Copilot CLI and others)
access to MySQL or MariaDB while the credentials stay inside the server. Reads work out of the box. Writes and DDL are
separate tools that each connection has to enable.

- **Protocol:** MCP 2025-11-25 over stdio, using the official MCP Java SDK (2.1.0). No Spring, no Quarkus.
- **Servers:** MySQL 8.0 and 8.4, MariaDB 10.11 and 11.4. The server detects which one it is talking to;
  there is nothing to configure.
- **Java:** 21 or newer.

Status: phases 0–2 of the build plan are done (skeleton, read path, writes and DDL). Remote mode (Streamable HTTP)
and the 2026-07-28 protocol revision come later.

## Why another MySQL MCP server

Most MySQL MCP servers have one tool that runs any SQL, guarded by a read-only flag. Read-only
modes that rely on a single layer keep getting bypassed: stacked statements (`COMMIT; DROP ...`),
`WITH ... DELETE`, `SET` statements, versioned comments that MySQL executes but parsers skip. This
server stacks several independent layers, so a gap in one is caught by the next:

| # | Layer | What it does |
| --- | --- | --- |
| 1 | MySQL grants | The account is the real boundary. Read profiles should use an account with `SELECT` (and `SHOW VIEW`) only. |
| 2 | Grant self-check | At startup the server runs `SHOW GRANTS` (including active roles). A read-only profile whose account can write gets a warning, or is refused with `requireReadOnlyGrants: true`. |
| 3 | Driver settings | The server builds the JDBC URL itself: `allowMultiQueries=false`, `allowLoadLocalInfile=false`, `allowUrlInLocalInfile=false`, `autoDeserialize=false`. No profile can turn them on. |
| 4 | Statement policy | Exactly one statement, whose type must match the tool. See below. |
| 5 | Transactions | Reads: `SET SESSION TRANSACTION READ ONLY` (the layer that stops DDL, which commits implicitly), `START TRANSACTION READ ONLY`, always `ROLLBACK`. Writes: one transaction, rolled back when too many rows change or on `dry_run`. |
| 6 | Session reset | Every time a connection leaves the pool: leftover transactions are rolled back, and time limits, `sql_safe_updates` and the read-only flag are set again. |
| 7 | Resource limits | `max_execution_time` on MySQL or `max_statement_time` on MariaDB, JDBC query timeout, short lock waits, row limit, cell size limit, response size limit. |
| 8 | Data reach | Per-profile `schemas` allowlist, `denyTableData` patterns, and masked columns: `maskColumns` plus secret-looking names by default (best effort: views can get around them). |
| 9 | Audit log | One JSON line per call. |

### Statement policy

Every statement is read twice and both readings must agree:

1. A tokenizer that follows MySQL's own lexing rules decides what is code and what is data. It
   rejects `;` (except one at the end), versioned comments `/*! ... */` (MySQL runs them), optimizer
   hints `/*+ ... */` (they can override time limits), `:=` assignments, and forbidden functions such as
   `SLEEP`, `BENCHMARK`, `GET_LOCK` and `LOAD_FILE`, even when written as `` `SLEEP`(1) `` (MySQL still
   calls the built-in). It also knows that `--1` is not a comment in MySQL. Strings are lexed with
   and without backslash escapes, so a statement whose meaning depends on the server's
   `NO_BACKSLASH_ESCAPES` mode is rejected.
2. JSqlParser parses a copy with every comment removed and every string replaced by a placeholder,
   so it sees exactly the code MySQL will run. Its statement type must match the tokenizer's, and its
   syntax tree supplies the table names for the data-reach checks. A scan of the tokens adds the
   names in places JSqlParser's table finder skips (a subquery in a window's `OVER (...)`,
   `VALUES ROW((SELECT ...))`, `(TABLE t)`), and both sets are checked. A CTE may not take the name
   of a denied table, because outside its own scope that name still means the real table.

| Tool | Accepts |
| --- | --- |
| `run_query` | `SELECT` (including `WITH ... SELECT`), `TABLE`, `VALUES`, `SHOW`, `DESCRIBE`, `EXPLAIN` of a query |
| `execute_write` | `INSERT`, `UPDATE`, `DELETE`, `REPLACE` (and `WITH ... UPDATE/DELETE`); `CALL` if the profile sets `allowCall` |
| `execute_ddl` | `CREATE`/`ALTER`/`DROP`/`TRUNCATE`/`RENAME` of tables, views and indexes; `DROP`, `TRUNCATE`, `ALTER ... DROP` and `CREATE OR REPLACE TABLE` need `allowDrop` |

Always rejected: `SET`, `USE`, transaction control, `LOCK`/`UNLOCK TABLES`, `GRANT`/`REVOKE`, user
management, `LOAD DATA`, `HANDLER`, `PREPARE`/`EXECUTE`, `DO`, `KILL`, `SELECT ... INTO`
(`OUTFILE`, `DUMPFILE` or variables), `DEFINER` clauses, temporary tables, `FEDERATED` connections,
`DATA DIRECTORY`, and anything that changes the `mysql`, `sys`, `information_schema` or
`performance_schema` schemas. Reads also reject `FOR UPDATE`, `FOR SHARE`, `LOCK IN SHARE MODE` and
MariaDB sequence changes (`NEXT VALUE FOR`, `NEXTVAL`, `SETVAL`). Writes to tables that cannot roll
back (such as MyISAM or Aria) are rejected, because the affected-row limit
and `dry_run` depend on rollback.

Anything the parser does not understand is rejected. JSqlParser does not cover all MySQL syntax, so
some valid statements are refused (for example `SELECT HIGH_PRIORITY 1`); the known cases are listed
as tests in `StatementPolicyCorpusTest`.

`schemas` decides which databases a statement may read or change and what `search_objects` and
`describe_table` show. It does not hide names: `SHOW TABLES` and `information_schema` still list
other databases' tables and columns, though never their rows. To hide something completely, leave it
out of the account's grants; MySQL then leaves it out of the metadata too.

`denyTableData` keeps a table's structure in view and its rows out: `search_objects`, `describe_table`,
`SHOW` and `DESCRIBE` show it, so the agent can write queries against it, but any statement that uses
it is refused, `EXPLAIN` and DDL included (both can reveal values, for example through a failing
`CHECK` constraint). The older `denyTables` key is read the same way (with a warning to rename it): it
used to leave tables out of search and describe too, which only made agents guess their columns.

Masked columns come back as `***`, and the result says which ones. Every connection masks names that
look like secrets unless `maskSecrets: false`: `*password*`, `*passwd*`, `pwd`, `secret`, `*_secret`,
`token`, `*_token`, `*api_key*`, `*apikey*`, `*auth_key*`, `*private_key*`, `*access_key*`,
`*signing_key*`, `*encryption_key*`, `*credential*`, `salt`, `pin`, `*_pin`, `pin_code`, `pincode`, `otp`, `totp*`,
`cvv`, `cvc`, `*card_number*` and a few variants (the list is `SecretColumns.PATTERNS`). They are
narrow on purpose: `pin` but not `shipping` or `pin_to_top`, `*_token` but not `prompt_tokens`.
`maskColumns` adds more, such as `email`. A `***` alone would not keep a value private, since `WHERE token LIKE 'a%'`
or `LEFT(token, 4)` reveal it a step at a time, so a statement may not name a masked column anywhere
except as the column a write sets (`UPDATE ... SET token = NULL`, an `INSERT` column list). `SELECT *`
still works in the outermost `SELECT`; inside a subquery, CTE, `UNION`, view or `INSERT ... SELECT` it
is refused, as are `ORDER BY 2` next to `*` and `NATURAL JOIN`, which use columns without naming them.
`describe_table` and `search_objects` mark masked columns, and `list_connections` lists the blocked
tables and masks. For rows rather than columns (only some customers, say), give
the account a view with a `WHERE` and grant it that view instead of the table.

A connection with any of these settings also refuses the places where the server keeps copies of
values: the `mysql`, `performance_schema` and `sys` schemas (column statistics and histograms, recent
SQL text), `SHOW PROCESSLIST`, and every `information_schema` table except the ones that only describe
structure (`TABLES`, `COLUMNS`, `STATISTICS`, constraints, routines and similar). Without that, a
histogram in `information_schema.COLUMN_STATISTICS` or MariaDB's `mysql.column_stats` would show
values from a blocked table or a masked column. Since the secret masks are on by default, so is this; a
connection with `maskSecrets: false` and no other limits reads them as before.

## Tools

| Tool | Tier | Inputs | Returns |
| --- | --- | --- | --- |
| `list_connections` | read | none | Name, description, access level, default schema, server version, status, blocked tables and masks. Never host, user or password. |
| `search_objects` | read | `connection`, `type?` (schema, table (default), view, column, index, routine), `pattern` (or `query`), `schema?`, `detail` (names, summary, full), `limit` | Matching objects. Start with names and ask for more detail on the few that matter. When nothing matches, the answer names tables or columns that do. |
| `describe_table` | read | `connection`, `table`, `schema?` | Columns, types, nullability, defaults, keys, indexes, foreign keys, row estimate |
| `run_query` | read | `connection`, `sql`, `max_rows?` | `{columns: [{name, type}], rows: [[...]], truncated, rowCount, elapsedMs}` |
| `explain_query` | read | `connection`, `sql`, `format` (tree, json), `analyze?` | The plan. `analyze` runs the statement, so it only works for SELECT. MariaDB has no tree format: you get the classic `EXPLAIN` table, and `analyze` uses MariaDB's `ANALYZE`. |
| `execute_write` | write | `connection`, `sql`, `max_affected_rows?`, `dry_run?` | Affected rows, generated keys, whether it committed or rolled back. Each call is its own transaction. A dry run also shows the rows it would change, before and after. On a connection with `confirmChanges`, the user's answer. |
| `execute_ddl` | ddl | `connection`, `sql` | Success, warnings, and a note that DDL commits immediately (and, without `allowDrop`, that this connection cannot undo it). On a connection with `confirmChanges`, the user's answer. |
| `open_setup` | setup | none | Opens the setup page in the user's browser. The agent never gets the link. |
| `propose_connection` | setup | `name`, `reason`, `host?`, `port?`, `tunnel?`, `user?`, `database?`, `description?`, `access?`, `schemas?`, `denyTableData?`, `maskColumns?`, `sslMode?`, `allowPublicKeyRetrieval?` | Shows the proposal in the setup page and waits up to 3 minutes: `approved`, `rejected` or `pending`. Only with `setup.agentProposals: true`. |

`execute_write` and `execute_ddl` are only registered when at least one connection allows them, and
their `connection` argument only lists those connections. When there is only one connection, the read
tools may leave `connection` out; writes and DDL always name it. The other read tools appear once there is
a connection. Read tools are annotated `readOnlyHint`, write tools `destructiveHint`, so clients can
run reads without asking and ask before writes.

The tool list follows the config file while the server runs (see below), and the server sends
`notifications/tools/list_changed` when it changes.

### Privacy review

The default masks catch the usual names. They miss secrets under harmless names: a key-value table
(`cfg_key`, `cfg_val`) whose values are API keys, another system's connection settings, a JSON
`config` column, recovery codes. The agent can look for those from names, types and comments only,
without reading a row, and propose blocked tables and masks for you to approve:

- After you approve a new connection it proposed, the agent is told to offer this review.
- At any time, run the `review_privacy` prompt from your editor (in Claude Code,
  `/mcp__mysql__review_privacy <connection>`).

The agent lists every column in one `search_objects` call, checks which ones the masks already cover,
looks for key-value tables, credential tables and config blobs, checks that each pattern it suggests
matches only what it should (`*pin*` would also mask `shipping_fee`), shows you a table of findings,
and sends the ones you pick through `propose_connection`. Personal data (email, phone, IBAN) is listed
for you to decide, not masked by default.

### Approving changes

On a connection that can change data, every write and schema change waits for the user's approval
(`confirmChanges`, on by default for `read-write` and `ddl` connections). For a write, the server first
runs it in a transaction and rolls it back, then shows the user:

- the statement and how many rows it changed;
- for `UPDATE`, each row's old and new values (the key and the columns that change); for `DELETE`, the
  rows that would go; for `INSERT`, the new rows. At most 20 rows, masked columns stay `***`;
  `REPLACE`, `ON DUPLICATE KEY UPDATE`, multi-table statements and `CALL` show the count only;
- a box for a message to the agent.

If the user approves, the statement runs for real, and is rolled back if it now changes a different
number of rows than the user saw ("the data changed in between"). A schema change cannot be tried and
rolled back, so the user sees the statement, the tables it changes with their size, and a warning.
A statement that changes no rows runs without asking.

Where the question appears:

1. In the setup window (the same pop-up as for agent proposals), when a browser can be opened.
2. Otherwise in the editor's own dialog, through MCP elicitation, when the client supports it
   (Claude Code does). Accept runs the change, decline stops it.
3. Otherwise nowhere, and the change is refused. Nothing runs without an answer.

The agent never gets the window's link and cannot answer the editor's dialog, so it cannot approve
its own change. The agent gets the user's answer and message. A change waits up to 5 minutes, and one
change waits at a time. If the editor stops waiting first (the user pressed Esc, or the editor's tool
timeout ran out), the server withdraws the change, so a late click on "Run it" does nothing. If your
editor's tool timeout is shorter than 5 minutes (in Claude Code, `MCP_TOOL_TIMEOUT`), raise it to give
yourself the full time.

For runs where nobody watches (scripts, CI, headless agents), set `confirmChanges: false` on that
connection: changes then run at once, as before, within the connection's limits. The setup page has
a checkbox for it. Agent proposals cannot turn it off.

Values: integers up to `INT` are JSON numbers; `BIGINT` and `DECIMAL` are strings so no precision is
lost; dates and times are ISO 8601; binary values become `<binary N bytes>`; text longer than
`maxCellChars` is cut and marked, and the result says how to read the rest (`SUBSTRING` pieces as
columns of one query); `NULL` is `null`. Every result that contains database data starts with a line
saying the rows are data, not instructions.

## Build

```bash
mvn -q verify
```

That builds `target/mysql-mcp-server.jar` and runs all tests. The integration tests start MySQL 8.0
and 8.4 and MariaDB 10.11 and 11.4 with Testcontainers and skip themselves when Docker is not available. To build without them:

```bash
mvn -q package -DskipITs
```

The only downloads are Maven Central artifacts, so a company mirror that proxies Maven Central is
enough.

## Set up with the UI

```bash
java -jar mysql-mcp-server.jar --ui
```

This opens a local setup page: a wizard to add, test, edit and delete connections, the default
limits and audit settings, and a button that adds the server to Cursor (or the command for Claude
Code). It writes the same `config.yaml` described below, so you can switch between the UI and editing
by hand. Every save is checked by the server's own config loader first, and the previous file is kept
as `config.yaml.bak` (comments are not kept).

**Its own window.** When Chrome, Edge, Chromium or Brave is installed (Edge comes with Windows), the
page opens in that browser's app mode: a small window of its own without tabs or an address bar, like
a dialog. Otherwise it opens in a tab of your default browser. Set `BROWSER` to choose the command
yourself. Close (top right) stops the page and closes the window.

**Passwords.** "Save it on this computer" puts each password in its own file,
`~/.config/mysql-mcp-server/secrets/<name>`, readable only by your user account, and the config
refers to it with `file:`. That is the same protection `~/.pgpass`, `~/.my.cnf`, kubeconfig and
`~/.aws/credentials` rely on, and it works the same on macOS, Linux and Windows (where your profile
folder is already private to you). Keeping passwords out of `config.yaml` means the config is safe
to show or paste. The UI never sends a saved password back to the browser. Renaming a connection or
choosing "Save it on this computer" for a plain-text password moves it without retyping.

**Who can use the page.** Only you, on this computer:

- It listens on `127.0.0.1` only, so nothing on the network can connect.
- The link printed in the terminal carries a one-time code (in the `#fragment`, which browsers never
  send). The page trades it for a session token; without the token every API call is refused, so
  other user accounts on the same machine cannot use it either.
- Requests must name `127.0.0.1` or `localhost` with the right port in `Host` (stops DNS rebinding),
  foreign `Origin`s are refused (stops other websites), and changes must be JSON.
- A strict Content-Security-Policy allows only the page's own script and styles.
- It stops when you click Close, press Ctrl+C, or leave it idle for 30 minutes.

`--ui-port <n>` picks the port, `--no-browser` only prints the link.

**Find it again.** "Add to app launcher" on the Editor setup tab adds a *MySQL MCP Setup* entry that
opens this page for the same config, with the setup page's icon:

| System | Where it shows up | What is written |
| --- | --- | --- |
| Linux and BSD desktops | the app menu | `~/.local/share/applications/mysql-mcp-setup.desktop` and its icon (follows `XDG_DATA_HOME`) |
| macOS | Launchpad and Spotlight | `~/Applications/MySQL MCP Setup.app`, a small app that runs the jar (no Dock icon) |
| Windows | the Start menu | a shortcut in your Start menu folder, made by Windows' own shell, with `javaw` (no console window) |

It runs the same `java` and jar as the page you added it from, so after moving or upgrading the jar
the page shows the entry as out of date; click Update. Remove takes it out again. Everything goes
into your own folders and nothing needs admin rights. The page it opens stops like any `--ui` run
(Close, or 30 idle minutes).

**Changes apply without a restart.** A running server checks `config.yaml` every two seconds and
applies a changed file: new connections can be used at once, changed ones get a new pool (calls
already running finish on the old one), and the tool list is updated. A file that does not load is
ignored and the server keeps the last good config. Audit settings still need a restart. Clients
that do not handle `tools/list_changed` keep showing the old tool list until they reconnect, though
calls with the new connection names already work.

### Let the agent help

The agent can bring the setup page up itself, so you do not have to find the right command:

- `open_setup` opens the page in your browser. It is always available, also before there is a
  config file: the server starts without connections, offers only `list_connections` and
  `open_setup`, and gains the other tools as soon as you save a connection.
- With `setup.agentProposals: true` (a checkbox under Settings), `propose_connection` lets the agent
  fill in a connection for you: host, port or a tunnel command, user, database, access, schemas,
  tables whose rows are blocked, masked columns, TLS. It cannot turn off the secret masks or the
  approval of changes. A proposed tunnel can only be `kubectl`/`oc port-forward`, `ssh -N -L`,
  `cloud-sql-proxy` or `aws ssm start-session` with their usual options (no paths, no `ProxyCommand`,
  no remote commands); it is shown word for word, and neither Test nor Save runs it until you tick the
  box. The
  page opens with its suggestion, the agent's message in a box marked as unchecked, and a list of what
  changes. Changes that give the agent more (higher access, more schemas, fewer blocked tables or
  masked columns, weaker TLS, public key retrieval, a tunnel command) are highlighted and need a tick
  before you can test or save. Nothing is saved until you type the password
  and save; Reject tells the agent no. The tool waits up to three minutes for your answer, then
  tells the agent to check `list_connections` later; the proposal stays open for 15 minutes. A new
  proposal replaces the previous one. The window opened for a proposal closes itself once you have
  saved or rejected it.

The agent never sees the page's link or anything typed there: the server opens the browser itself
(through `BROWSER` when set) with a fresh one-time code, so the agent cannot sign in and approve its
own proposal. A saved password is only used for the address it was saved for: when the host, port,
tunnel command or user of a connection changes, in a proposal or by hand, the password must be typed
again, so a proposal cannot redirect a saved password to another server.

This protects you from an agent that can only use this server's tools. An agent that can run shell
commands as you can edit `config.yaml` directly; approval in the browser is no boundary against it.
On a machine without a browser (Linux without a graphical session), both tools say so and the agent
asks you to run `--ui`.

## Configure

The server reads `~/.config/mysql-mcp-server/config.yaml` (or `$XDG_CONFIG_HOME/...`), or the file
given with `--config`. Keep it outside your repositories and readable only by you (`chmod 600`); the
server warns when other users can read it.

```yaml
defaults:
  maxRows: 200              # hard cap per call; a tool call may ask for fewer
  maxCellChars: 1000
  maxResponseKb: 64
  queryTimeoutSeconds: 15
  lockWaitTimeoutSeconds: 5
  maxAffectedRows: 1000     # writes that change more rows are rolled back
audit:
  file: ~/.local/state/mysql-mcp-server/audit.jsonl
  logSql: true
setup:
  agentProposals: false     # let the agent propose connections for you to approve in the browser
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
    denyTableData: ["*.integration_tokens", "*.user_secrets"]
    maskColumns: ["email", "*_iban"]   # added to the secret-looking defaults
  prod-k8s:
    description: Production replica in Kubernetes, read only
    tunnel: kubectl port-forward -n db svc/mysql-replica {port}:3306
    user: mcp_ro
    password: file:~/.config/mysql-mcp-server/secrets/prod-k8s
```

Unknown keys are errors, so a typo cannot silently switch a check off. Run
`java -jar mysql-mcp-server.jar --check` to validate the file, resolve secrets, connect to every
profile and check its grants.

### Connection profile keys

| Key | Default | Meaning |
| --- | --- | --- |
| `description` | empty | Shown by `list_connections` |
| `host`, `port` | –, 3306 | Server address |
| `tunnel` | none | Instead of `host`/`port`: a command that forwards a local port to the server, with `{port}` where the local port goes (see Tunnels) |
| `database` | none | Default schema for unqualified table names |
| `user`, `password` | –, none | Account. `password` is a reference, see below |
| `access` | `read-only` | `read-only`, `read-write` or `ddl`; decides which tools accept the connection |
| `allowDrop` | false | Allow `DROP`, `TRUNCATE` and `ALTER ... DROP` (needs `ddl`) |
| `allowCall` | false | Allow `CALL` in `execute_write` (needs `read-write` or `ddl`) |
| `confirmChanges` | true when writable | Ask the user before each write or schema change, with a before/after preview (see Approving changes) |
| `requireReadOnlyGrants` | false | Refuse a `read-only` profile whose account can write |
| `sslMode` | `PREFERRED` | Connector/J `sslMode` |
| `allowPublicKeyRetrieval` | false | Needed for `caching_sha2_password` without TLS (local docker) |
| `schemas` | all | Schemas the agent may touch (`information_schema` is always readable) |
| `denyTableData` | none | `schema.table` glob patterns, case-insensitive (`*.secrets` or bare `secrets` match any schema); the structure of these tables stays visible, statements that use their rows are refused. `denyTables` is read as the same list |
| `maskSecrets` | true | Mask columns whose names look like secrets (see Data reach) |
| `maskColumns` | none | More column-name globs to mask, in every table (`cfg_val`, not `app_config.cfg_val`): values come back as `***`, and statements may not use them except as columns a write sets |
| `poolSize` | 2 | Maximum pooled connections |
| `connectTimeoutSeconds` | 10 | TCP connect timeout |
| any key from `defaults` | `defaults` | Per-connection limit override |

### Tunnels

For a database you reach through `kubectl port-forward`, `ssh -L`, `cloud-sql-proxy` or similar, give
the command instead of `host` and `port`, with `{port}` where the local port goes:

```yaml
    tunnel: kubectl port-forward -n db svc/mysql {port}:3306
    # tunnel: ssh -N -L {port}:db.internal:3306 bastion
    # tunnel: cloud-sql-proxy --port {port} my-project:europe-west1:orders
```

The server picks a free port on 127.0.0.1, starts the command when the connection is first used (not
when the editor starts; `--check` starts it too), waits until the port accepts connections, and then
connects to it. It starts the command again if it has exited, stops it after 15 minutes without
queries, and stops it when the server exits. The command runs without a shell (quotes group words,
`~` at the start of a word means your home folder; pipes, `&&` and `$VARS` do not work), from PATH or
the usual install folders, with your own logins (kubeconfig, SSH agent, cloud credentials). Its
output goes to the log and to Test on the setup page, never to the agent, since it can name hosts and
pods. `sslMode: VERIFY_IDENTITY` will usually fail through a tunnel, because the certificate names
the real host, not 127.0.0.1.

### Secrets

`password` is a reference, not a value:

- `${env:NAME}`: an environment variable.
- `file:/path/to/secret`: a file (trailing newlines removed; the server warns if others can read it).
  This is what `--ui` writes.
- `cmd:<command>`: a command that prints the password, run with `/bin/sh -c` (`cmd.exe /c` on
  Windows). On macOS, `cmd:security find-generic-password -s mysql-mcp-staging -w` reads the Keychain.
- Anything else is a plain-text password, which works but logs a warning (fine for a local docker DB).

The agent only ever sees connection names. Host, port, user and JDBC URL never appear in tool output
or error messages; full details go to stderr and the audit log. On the same machine this keeps the
credentials out of the model's context, but an agent with a shell can still read the config file or
run the same `security` command. A Keychain item can be set to ask before each access. If the agent
must have no way to reach the credentials at all, wait for remote mode (phase 3).

### MySQL accounts

The grants are the security boundary; everything else is a second line. A read-only account:

```sql
CREATE USER 'mcp_ro'@'%' IDENTIFIED BY '...';
GRANT SELECT, SHOW VIEW ON orders.* TO 'mcp_ro'@'%';
-- Sensitive tables: grant only the columns the agent needs.
-- GRANT SELECT (id, name, created_at) ON orders.customers TO 'mcp_ro'@'%';
```

Do not give it `FILE`, `PROCESS`, `SUPER` or any write privilege. Keep write tools off for any
connection whose data includes text written by outsiders (tickets, comments, user names), or keep
human approval on for every write: read plus write on the same database is enough for a prompt
injection to leak data.

## Use it from a client

Build the jar on the machine that runs the client and point the client at it. The JVM flags are
optional; they lower memory use (about 90 MB RSS) and startup time.

**Cursor**, in `~/.cursor/mcp.json` (the global file, so the paths never get committed):

```json
{
  "mcpServers": {
    "mysql": {
      "command": "java",
      "args": ["-Xmx64m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
               "-jar", "/path/to/mysql-mcp-server.jar",
               "--config", "/path/to/.config/mysql-mcp-server/config.yaml"]
    }
  }
}
```

If you prefer environment variables for secrets, Cursor fills in `${env:NAME}` in `command`, `args` and
`env`.

**Claude Code:**

```bash
claude mcp add mysql -s user -- java -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -jar /path/to/mysql-mcp-server.jar --config /path/to/config.yaml
```

Then allow the read tools in your permission settings. Leave the write tools on ask, or, on
connections with `confirmChanges`, allow them too: the server then asks you itself, with the rows
before and after, which says more than the editor's prompt:

```json
{
  "permissions": {
    "allow": [
      "mcp__mysql__list_connections",
      "mcp__mysql__search_objects",
      "mcp__mysql__describe_table",
      "mcp__mysql__run_query",
      "mcp__mysql__explain_query"
    ]
  }
}
```

## Audit log

One JSON line per tool call, in `audit.file` (created readable by its owner only):

```json
{"time":"2026-11-17T16:47:35.506Z","client":"claude-code 2.1.0","tool":"run_query","connection":"staging","statementType":"SELECT","sql":"SELECT * FROM customers LIMIT 5","rows":5,"durationMs":19,"outcome":"ok"}
```

`outcome` is `ok`, `rejected` (by the policy) or `error`. Set `logSql: false` to leave the SQL out, or
`enabled: false` to turn the log off.

## Operational notes

- stdout carries only the MCP protocol; all logs go to stderr. Raise the log level with
  `-Dorg.slf4j.simpleLogger.defaultLogLevel=debug`.
- At startup every profile is probed in parallel for up to 3 seconds. A read-only profile with
  `requireReadOnlyGrants` whose account can write stops the server from starting. A database that
  does not answer in time is checked again on first use, and the profile stays unusable until its
  check passes.
- The server exits when the client closes stdin.

## Development

See [CLAUDE.md](CLAUDE.md) for the build command, the code layout and the rules every change must
keep. In short: never write to stdout, and every new statement type comes with classifier tests.

## License

Apache-2.0. The jar bundles MySQL Connector/J, which is GPLv2 with the Universal FOSS Exception.
