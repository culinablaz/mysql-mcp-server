# Configuration

The setup page (`safer-sql-mcp setup`) writes this file for you; this page is the reference for editing it by hand.
Both can be mixed: the page reads what you wrote, and every save is checked by the server's own
loader first. The previous file is kept as `config.yaml.bak` (comments are not kept).

## Where it lives

The server reads `~/.config/safer-sql-mcp/config.yaml` (or `$XDG_CONFIG_HOME/safer-sql-mcp/...`),
or the file given with `--config`.

Before version 0.8.0 the server was called mysql-mcp-server and used `~/.config/mysql-mcp-server`. That folder is
not moved, changed or looked for. The server reads a file there only when `--config` names it, as editors set up
before 0.8.0 do until you click **Update** (see
[Coming from mysql-mcp-server](../README.md#coming-from-mysql-mcp-server)).

Keep the file outside your repositories and readable only by you (`chmod 600`); the server warns when other
users can read it.

A running server checks the file twice a second and applies a change once the file has stayed the
same for one more check, so a half-written file is never applied. New connections can be used at
once, and changed ones get a new pool (calls already running finish on the old one). The editor's
tool list does not need to change for that: the tools take any connection name and check it when they
are called ([tools.md](tools.md#which-tools-appear)). A file that does not load, or a missing or empty
file, is ignored: the server keeps the last good config, and `list_connections` tells the agent
(without details). Audit settings still need a restart.

### Edits made outside the setup page

Anyone who can write the file can edit it: you in a text editor, a script, or an agent with file
tools. So the server only takes such an edit as it is when it gives the agent less:

- **Applies at once:** lower access, fewer `schemas`, more `denyTableData` or `maskColumns`, stronger
  `sslMode`, descriptions, a removed connection, and limits, except the two below.
- **Waits for you:** a new connection; another host, port, tunnel command, user or password reference;
  higher `access`; `allowDrop` or `allowCall` on; `confirmChanges` or `requireReadOnlyGrants` off;
  more `schemas`; fewer `denyTableData` or `maskColumns`; weaker `sslMode`;
  `allowPublicKeyRetrieval` on; a higher `queryTimeoutSeconds` (a read could then run that long without
  asking you); a higher `maxAffectedRows` on a connection with `confirmChanges: false` (there it is the
  only cap on what one write can change); the audit log off, moved or without SQL; `setup.approveIn`
  going from `window` to `editor`.

Until you answer, the connection keeps its earlier settings (a new one is not loaded, and its `cmd:`
password does not run). The setup page lists the waiting changes at the top, with **Keep them** and
**Undo them**, and cannot save anything else until you choose. For a new connection it shows the address,
what the agent could do, and any command that would run on your computer. The agent is told that changes
wait for you, also when it tries to use a connection that is on hold. `--check` leaves out what is on hold
and says so.

The server compares the file with a copy of what you last saved or confirmed, kept in
`secrets/config.yaml.confirmed`. The first time a server starts with a file, it takes that file as yours. If a
server first starts without one, a file you write by hand later waits for you once.

This catches edits, not attacks: a program that can write your files can also change that copy. See
[Security design](security.md#edits-to-the-config-file).

## Example

```yaml
defaults:
  maxRows: 200              # hard cap per call; a tool call may ask for fewer
  maxCellChars: 1000
  maxResponseKb: 64
  queryTimeoutSeconds: 15  # per statement; agents see it in list_connections
  lockWaitTimeoutSeconds: 5
  maxAffectedRows: 1000     # writes that change more rows are rolled back
  maxApprovedQueryTimeoutSeconds: 300  # a read that hits the time limit asks you to let it run this long; 0: never ask
audit:
  file: ~/.local/state/safer-sql-mcp/audit.jsonl
  logSql: true
setup:
  agentProposals: true      # the agent may propose connections for you to approve (false hides it)
  approveIn: auto           # where changes ask for your approval: auto (a card in the chat where that is safe,
                            # otherwise the setup window; the default), window (always the setup window) or
                            # editor (its own dialog first), see security.md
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
    password: "cmd:security find-generic-password -s safer-sql-staging -w"
    access: read-only
    sslMode: VERIFY_IDENTITY
    requireReadOnlyGrants: true
    schemas: [orders, catalog]
    denyTableData: ["*.integration_tokens", "*.user_secrets"]
    maskColumns: ["*password*", "api_key", "email"]
  prod-k8s:
    description: Production replica in Kubernetes, read only
    tunnel: kubectl port-forward -n db svc/mysql-replica {port}:3306
    user: mcp_ro
    password: file:~/.config/safer-sql-mcp/secrets/prod-k8s
```

Unknown keys are errors, so a typo cannot silently switch a check off. Run
`safer-sql-mcp --check` to validate the file, resolve secrets, connect to every
connection and check its grants.

## Connection keys

| Key | Default | Meaning |
| --- | --- | --- |
| `description` | empty | Shown by `list_connections` |
| `type` | `mysql` | Which database: `mysql` (also MariaDB; `mariadb` means the same) or `postgres` (`postgresql` means the same, see [PostgreSQL](#postgresql)). The server finds out the product and version itself when it connects |
| `host`, `port` | –, 3306 (5432 for `postgres`) | Server address |
| `tunnel` | none | Instead of `host`/`port`: a command that forwards a local port to the server, with `{port}` where the local port goes (see Tunnels) |
| `database` | none | Default schema for unqualified table names. For `postgres`: the database to connect to (required) |
| `user`, `password` | –, none | Account. `password` is a reference, see Secrets |
| `access` | `read-only` | `read-only`, `read-write` or `ddl`; decides which tools accept the connection |
| `allowDrop` | false | Allow `DROP`, `TRUNCATE`, `ALTER ... DROP` and engine changes that can lose rows (needs `ddl`) |
| `allowCall` | false | Allow `CALL` in `execute_write` (needs `read-write` or `ddl`) |
| `confirmChanges` | true when writable | Ask before each write or schema change, with a before/after preview ([security.md](security.md#approving-changes)) |
| `requireReadOnlyGrants` | false | Refuse a `read-only` connection whose account can write. Without it, such an account gets a warning in the log and on the setup page |
| `sslMode` | `PREFERRED` | Connector/J `sslMode`. For `postgres` it maps to PgJDBC's `sslmode` (`VERIFY_IDENTITY` is `verify-full`) |
| `allowPublicKeyRetrieval` | false | Needed for `caching_sha2_password` without TLS (local docker) |
| `schemas` | all | Databases the agent may touch (`information_schema` is always readable). For `postgres`: schemas in that database, and the first one is where unqualified names are looked up (else `public`) |
| `denyTableData` | none | `schema.table` glob patterns, case-insensitive (`*.secrets` or bare `secrets` match any schema): the structure stays visible, statements that use the rows are refused. `denyTables` is read as the same list |
| `maskColumns` | none | Column-name globs to mask in every table (`cfg_val`, not `app_config.cfg_val`): values come back as `***`, and statements may not use them except as columns a write sets |
| `privacyReviewed` | false | You answered the offer of a privacy review: `list_connections` stops telling the agent to offer one while nothing is masked or blocked. It changes no access |
| `poolSize` | 2 | Maximum pooled connections |
| `connectTimeoutSeconds` | 10 | TCP connect timeout |
| any key from `defaults` | `defaults` | Per-connection limit override |

`maskSecrets` from earlier versions is no longer used and logs a warning: there is no built-in mask
list any more. Ask your agent for a privacy review (`review_privacy`) to fill in `maskColumns`, then
remove the key.

## Tunnels

For a database you reach through `kubectl port-forward`, `ssh -L`, `cloud-sql-proxy` or similar, give
the command instead of `host` and `port`, with `{port}` where the local port goes:

```yaml
    tunnel: kubectl port-forward -n db svc/mysql {port}:3306
    # tunnel: kubectl --kubeconfig ~/.kube/staging.yaml -n db port-forward statefulset/mysql {port}:3306
    # tunnel: ssh -N -L {port}:db.internal:3306 bastion
    # tunnel: cloud-sql-proxy --port {port} my-project:europe-west1:orders
```

The server picks a free port on 127.0.0.1, starts the command when the connection is first used (not
when the editor starts; `--check` starts it too), waits until the port accepts connections, and then
connects to it. It starts the command again if it has exited, stops it after 15 minutes without
queries, and stops it when the server exits. The command runs without a shell (quotes group words,
`~/` at the start of a word or after `--flag=` means your home folder; pipes, `&&` and `$VARS` do not
work), from PATH or
the usual install folders, with your own logins (kubeconfig, SSH agent, cloud credentials). Its
output goes to the log and to Test on the setup page, never to the agent, since it can name hosts and
pods. `sslMode: VERIFY_IDENTITY` will usually fail through a tunnel, because the certificate names
the real host, not 127.0.0.1.

## Secrets

`password` is a reference, not a value:

- `file:/path/to/secret`: a file (trailing newlines removed; the server warns if others can read it).
  This is what the setup page writes: one file per connection,
  `~/.config/safer-sql-mcp/secrets/<name>`, readable only by your user account (on Windows, with the
  rights of that folder). That is the same
  protection `~/.pgpass`, `~/.my.cnf`, kubeconfig and `~/.aws/credentials` rely on.
- `${env:NAME}`: an environment variable.
- `cmd:<command>`: a command that prints the password, run with `/bin/sh -c` (`cmd.exe /c` on
  Windows). On macOS, `cmd:security find-generic-password -s safer-sql-staging -w` reads the Keychain.
- Anything else is a plain-text password, which works but logs a warning (fine for a local docker DB).

Two connections with the same login have two files; renaming a connection moves its file.

## MySQL accounts

The grants are the security boundary; everything else is a second line. A read-only account:

```sql
CREATE USER 'mcp_ro'@'%' IDENTIFIED BY '...';
GRANT SELECT, SHOW VIEW ON orders.* TO 'mcp_ro'@'%';
-- Sensitive tables: grant only the columns the agent needs.
-- GRANT SELECT (id, name, created_at) ON orders.customers TO 'mcp_ro'@'%';
```

Do not give it `FILE`, `PROCESS`, `SUPER` or any write privilege.

## PostgreSQL

PostgreSQL 15 and later works with `type: postgres`, with the same keys and tools as MySQL. As with
MySQL, use a database account that has only the rights the agent needs, like the one below. What differs from
MySQL is in [security.md](security.md#postgresql). On the setup page, pick **PostgreSQL** in a connection's first
step; in the config file it looks like this:

```yaml
connections:
  reporting:
    type: postgres
    host: db.internal
    user: mcp_ro
    password: ${env:PG_PASSWORD}
    database: app            # the database to connect to
    schemas: [sales, public] # unqualified names are looked up in sales
```

A read-only account:

```sql
CREATE ROLE mcp_ro LOGIN PASSWORD '...';
GRANT CONNECT ON DATABASE app TO mcp_ro;
GRANT USAGE ON SCHEMA sales TO mcp_ro;
GRANT SELECT ON ALL TABLES IN SCHEMA sales TO mcp_ro;
```

Do not make it a superuser or give it `pg_read_server_files`, `pg_execute_server_program`,
`pg_write_all_data` or ownership of tables: the grant check warns about each of them.

## Audit log

One JSON line per tool call, in `audit.file` (created readable by its owner only):

```json
{"time":"2026-11-17T16:47:35.506Z","client":"claude-code 2.1.0","tool":"run_query","connection":"staging","statementType":"SELECT","sql":"SELECT * FROM customers LIMIT 5","rows":5,"durationMs":19,"outcome":"ok"}
```

`outcome` is `ok`, `rejected` (by the policy) or `error`. Set `logSql: false` to leave the SQL out, or
`enabled: false` to turn the log off.

The file does not grow without limit: at 10 MB it becomes `audit.jsonl.1`, and the three most recent
older files are kept (`.1` to `.3`), so the log takes at most about 40 MB. With `logSql` on, the lines
hold the statements as the agent wrote them, including any names or values typed into a `WHERE`.

## Command line

| Command or flag | Meaning |
| --- | --- |
| `setup` (or `--ui`) | Open the setup page instead of serving MCP. With no command, a terminal gets this |
| `serve` | Serve MCP on stdin and stdout. With no command, anything but a terminal (an editor) gets this |
| `--config <file>`, `-c` | Config file to use |
| `--ui-port <n>` | Port for the setup page |
| `--no-browser` | Print the setup page's link instead of opening it |
| `--check` | Validate the config, resolve secrets, connect to every connection and check its grants |
| `--version`, `--help` | |

## Operational notes

- stdout carries only the MCP protocol; all logs go to stderr. Raise the log level with
  `-Dorg.slf4j.simpleLogger.defaultLogLevel=debug`.
- At startup every connection is probed in parallel for up to 3 seconds. A read-only connection whose
  account can write gets a warning, or is refused with `requireReadOnlyGrants: true` (the agent is told it
  is disabled and why). Any connection whose account holds `FILE`, `SUPER`, `PROCESS`, routine privileges, `EXECUTE`,
  `GRANT OPTION`, `CREATE USER` or `ALL PRIVILEGES` gets a warning in the log, and **Test** on the setup page
  shows it. A database that
  does not answer in time is checked again on first use, and the connection stays unusable until its
  check passes.
- A config file that does not load at startup (a typo, an unknown key) does not stop the server: it starts
  without connections, `list_connections` tells the agent to send you to the setup page, and the file is
  applied as soon as it loads, without a restart. The reason is in the server's log, and `--check` prints it
  and exits with 78. A connection whose password cannot be read (a missing file or variable, a failing
  `cmd:`) is left out by itself and named in `list_connections`; the others work.
- The server exits when the client closes stdin.
- The JVM flags the setup page writes (`-Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1`) keep
  memory use around 90 MB and startup short. They are optional.
