# Security design

What the server checks, why, and where its protection ends. For the config keys mentioned here, see
[configuration.md](configuration.md).

## The idea

Most MySQL MCP servers have one tool that runs any SQL, guarded by a read-only flag. Read-only modes
that rely on a single layer keep getting bypassed: stacked statements (`COMMIT; DROP ...`),
`WITH ... DELETE`, `SET` statements, versioned comments that MySQL executes but parsers skip.

This server takes a different stance:

- **The MySQL account is the real boundary.** Give the agent an account with only the grants it
  needs. Everything below is a safeguard on top of it, in several layers so that a gap in one is
  caught by the next. No application-level check can be guaranteed against every statement a model
  writes: what the account can do, assume the agent can do.
- **Fail closed, without getting in the way.** A statement the server cannot read with certainty is
  refused, even when it is harmless. The ordinary statements an agent needs must still run: a safe
  statement that is refused is a bug, just as one that slips through is, and both are worth
  [reporting](../SECURITY.md).
- **The agent never holds the keys.** It picks a connection by name. The server never tells it the host,
  port, user, password or JDBC URL, and it cannot approve its own proposals or changes. (It can still ask
  the database about the account; see [where the protection ends](#where-the-protection-ends).)
- **You decide, the agent suggests.** The agent may propose a connection, blocked tables or masks;
  nothing takes effect until you approve it in the setup page.
- **No row is read to decide what is private.** The privacy review works from names, types and
  comments only.

## Layers

| # | Layer | What it does |
| --- | --- | --- |
| 1 | MySQL grants | The account is the real boundary. Read connections should use an account with `SELECT` (and `SHOW VIEW`) only. |
| 2 | Grant self-check | At startup the server runs `SHOW GRANTS` (including active roles). A read-only connection whose account can write gets a warning, or is refused with `requireReadOnlyGrants: true`. Accounts with `FILE`, `SUPER`, `PROCESS`, routine privileges, `EXECUTE`, `GRANT OPTION`, `CREATE USER` or `ALL PRIVILEGES` get a warning on any connection. **Test** on the setup page shows the result as badges. |
| 3 | Driver settings | The server builds the JDBC URL itself: `allowMultiQueries=false`, `allowLoadLocalInfile=false`, `allowUrlInLocalInfile=false`, `autoDeserialize=false`. No connection can turn them on. |
| 4 | Statement policy | Exactly one statement, whose type must match the tool. See below. |
| 5 | Transactions | Reads: `SET SESSION TRANSACTION READ ONLY` (the layer that stops DDL, which commits implicitly), `START TRANSACTION READ ONLY`, always `ROLLBACK`. Writes: one transaction, rolled back when too many rows change or on `dry_run`. |
| 6 | Session reset | Every time a connection leaves the pool: leftover transactions are rolled back, and time limits, `sql_safe_updates`, the collation (the database's own, on MySQL and MariaDB) and the read-only flag are set again. |
| 7 | Resource limits | `max_execution_time` on MySQL or `max_statement_time` on MariaDB, JDBC query timeout (a longer run only with your approval, see [Slow queries](#slow-queries)), short lock waits, row limit, cell size limit, response size limit. |
| 8 | Data reach | Per-connection `schemas` allowlist, tables whose rows are blocked (`denyTableData`), and masked columns (`maskColumns`). |
| 9 | Your approval | Writes and schema changes wait for your answer, with the rows before and after. So do edits to the config file made outside the setup page that give the agent more. |
| 10 | Audit log | One JSON line per call, rotated at 10 MB with three older files kept. |

## Statement policy

A tokenizer that follows MySQL's own lexing rules decides what is code and what is data. It
rejects `;` (except one at the end), versioned comments `/*! ... */` (MySQL runs them), optimizer
hints `/*+ ... */` other than the ones that only steer the plan (join order, join method, index
choice; `MAX_EXECUTION_TIME`, `SET_VAR` and `RESOURCE_GROUP` are refused because they override
limits or session settings), `:=` assignments, and forbidden functions such as
`SLEEP`, `BENCHMARK`, `GET_LOCK` and `LOAD_FILE`, even when written as `` `SLEEP`(1) `` (MySQL still
calls the built-in). It also knows that `--1` is not a comment in MySQL. Strings are lexed with
and without backslash escapes, so a statement whose meaning depends on the server's
`NO_BACKSLASH_ESCAPES` mode is rejected.

The tokens also give the statement's type and the tables it names, wherever they stand: joins,
subqueries, CTEs, a window's `OVER (...)`, `VALUES ROW((SELECT ...))`. A CTE may not take the name of
a blocked table, because outside its own scope that name still means the real table.

**Reads need no more than that.** They run in a read-only transaction that is rolled back, and SQL that
is not valid comes back with the server's own syntax error.

**Writes and schema changes are read a second time**, and both readings must agree. JSqlParser parses a
copy with every comment removed and every string replaced by a placeholder, so it sees exactly the
code MySQL will run. Its statement type must match the tokenizer's, and its syntax tree says which table
changes and adds its table names to the tokenizer's. JSqlParser reserves some words that MySQL takes
as ordinary names (`number`, `full`, `final`, `settings`, ...): when it cannot read a statement that uses
one as a name, the parser's copy gets that name in backticks and is parsed once more.

| Tool | Accepts |
| --- | --- |
| `run_query` | `SELECT` (including `WITH ... SELECT`), `TABLE`, `VALUES`, `SHOW`, `DESCRIBE`, `EXPLAIN` of a query (and MariaDB's `ANALYZE` of one) |
| `execute_write` | `INSERT`, `UPDATE`, `DELETE`, `REPLACE` (and `WITH ... UPDATE/DELETE`); `CALL` if the connection sets `allowCall` |
| `execute_ddl` | `CREATE`/`ALTER`/`DROP`/`TRUNCATE`/`RENAME` of tables, views and indexes; `DROP`, `TRUNCATE`, `ALTER ... DROP`, `CREATE OR REPLACE TABLE` and `ALTER ... ENGINE` to an engine that can lose the rows (such as BLACKHOLE or MEMORY) need `allowDrop` |

Always rejected: `SET`, `USE`, transaction control, `LOCK`/`UNLOCK TABLES`, `GRANT`/`REVOKE`, user
management, `LOAD DATA`, `HANDLER`, `PREPARE`/`EXECUTE`, `DO`, `KILL`, `SELECT ... INTO`
(`OUTFILE`, `DUMPFILE` or variables), `DEFINER` clauses, temporary tables, `FEDERATED` connections,
`DATA DIRECTORY`, and anything that changes the `mysql`, `sys`, `information_schema` or
`performance_schema` schemas. Reads also reject `FOR UPDATE`, `FOR SHARE`, `LOCK IN SHARE MODE` and
MariaDB sequence changes (`NEXT VALUE FOR`, `NEXTVAL`, `SETVAL`). Writes to tables that cannot roll
back (such as MyISAM or Aria) are rejected, because the affected-row limit and `dry_run` depend on
rollback. That holds for a table behind a view or an alias too: the server looks through the view to its
tables, and refuses the write when the account cannot see them (it needs `SHOW VIEW` on the view and some
privilege on its tables). If a trigger or a procedure changes a table that cannot roll back, the agent is told
that this part was not undone. Writes run with `sql_safe_updates`, so an `UPDATE` or `DELETE` without a key condition is
refused. That setting also refuses a key compared with a subquery (`WHERE id IN (SELECT ...)`); such a
statement is run again with it off for that one statement, still under the affected-row limit. A write
over the limit is rolled back, and the agent is told to ask you rather than split it. The limit counts
each write on its own, so on a connection with `confirmChanges: false` it does not cap several in a row.

Rows that a foreign key deletes or changes in other tables (`ON DELETE CASCADE`, `SET NULL`, `ON UPDATE
CASCADE`) are counted before the write runs. They count towards the affected-row limit, and the result and the
approval request name the tables. The server looks at foreign keys within the same database that the account
can see. It names a table without a count, and leaves it out of the limit, when the rows cannot be counted: a
multi-table `DELETE`, `REPLACE`, tables that refer to each other in a circle, or a count that takes longer than
5 seconds. Rows changed by triggers are not counted.

Invisible characters that change the direction of text (such as U+202E) are refused outside string literals,
because they can make a statement look like another one. Inside a string, the approval request shows them as
`[U+202E]`.

A write or schema change that JSqlParser does not understand is rejected. It does not cover all MySQL
syntax, so some valid ones are refused. The refusal says so and suggests how to rewrite the statement.

## Data reach

**Databases.** `schemas` decides which databases a statement may read or change and what
`search_objects` and `describe_table` show. It does not hide names: `SHOW TABLES` and
`information_schema` still list other databases' tables and columns, though never their rows. To
hide something completely, leave it out of the account's grants; MySQL then leaves it out of the
metadata too.

**Blocked tables.** `denyTableData` keeps a table's structure in view and its rows out:
`search_objects`, `describe_table`, `SHOW` and `DESCRIBE` show it, so the agent can write queries
against it, but any statement that uses it is refused, `EXPLAIN` and DDL included (both can reveal
values, for example through a failing `CHECK` constraint). The older `denyTables` key is read the same
way (with a warning to rename it): it used to leave tables out of search and describe too, which only
made agents guess their columns.

**Masked columns.** `maskColumns` lists column-name patterns, such as `*password*` or `api_key`.
Masked values come back as `***`, and the result says which columns were masked. A `***` alone would
not keep a value private, since `WHERE token LIKE 'a%'` or `LEFT(token, 4)` reveal it a step at a
time, so a statement may not name a masked column anywhere except as the column a write sets
(`UPDATE ... SET token = NULL`, an `INSERT` column list). `SELECT *` still works in the outermost
`SELECT`; inside a subquery, CTE, `UNION`, view or `INSERT ... SELECT` it is refused, as are
`ORDER BY 2` next to `*` and `NATURAL JOIN`, which use columns without naming them.
`describe_table` and `search_objects` mark masked columns, and `list_connections` lists the blocked
tables and masks.

A masked value must not come back by another road either. The server's own error messages quote row
values (`Duplicate entry '1-secret-token' for key ...` after an `UPDATE` of another column of that
key, `Incorrect integer value: 'secret-token'` after `ALTER TABLE ... MODIFY token INT`), so on a
connection with masks those values are replaced by `***` in errors and warnings, whichever column
they come from. `ALTER TABLE ... RENAME COLUMN` and `CHANGE` are refused when the new name would no
longer be masked.

Masks are best effort. A view the account can read may still expose the value under another name.
And a mask cannot hide whether a write went through: where a unique key covers a masked column, an
agent that may write learns from the duplicate-key error whether the exact value it tried to insert
already exists (a `dry_run` tells it without changing anything). That confirms a guess, one value per
call, and never shows a stored value; it matters for values that can be guessed, such as an email
address, and not for tokens or hashes. If that is too much, leave `INSERT` and `UPDATE` on that table
out of the account's grants.

There is no built-in list of masks. Which names hold secrets differs from one database to the next
(`*pin*` masks `voucher_pin` but also `shipping_fee`), so each connection's masks are its own, and the
privacy review below suggests them.

**Rows, not columns.** For a subset of rows (only some customers, say), give the account a view with a
`WHERE` and grant it that view instead of the table.

**Copies of values.** A connection with any of these settings also refuses the places where the
server keeps copies of values: the `mysql`, `performance_schema` and `sys` schemas (column statistics
and histograms, recent SQL text), `SHOW PROCESSLIST`, and every `information_schema` table except the
ones that only describe structure (`TABLES`, `COLUMNS`, `STATISTICS`, constraints, routines and
similar). Without that, a histogram in `information_schema.COLUMN_STATISTICS` or MariaDB's
`mysql.column_stats` would show values from a blocked table or a masked column.

**`SHOW` with a subquery.** `SHOW TABLES WHERE (SELECT ...)` reads rows like a query, and shows them through
the lines it lists or an error message. A connection with any of these settings refuses it; `LIKE` and a
plain `WHERE` still work.

**Stored functions.** A stored function reads whatever its author wrote, and the statement that calls
it names none of those tables: `SELECT app.get_token(42)` could return a row from a blocked table. So
a connection with any of these settings refuses calls to stored functions: every call written with its
schema (`app.fn(...)`), and a bare `fn(...)` when the server lists `fn` as a stored function of the
connection's database that the account may run (the list is read from the server and refreshed every
30 seconds). The servers ignore accents in these names (`gét_token` runs `get_token`), so the check does
too. Built-in functions are not affected. A stored function that shares its name with a
built-in one is refused as well, although MySQL and MariaDB run the built-in one for a bare call:
there is no list of built-in names to check against, so the rule errs on the side of refusing. Loadable
functions (UDFs) are covered only when the account can read `mysql.func`. Views, triggers and
procedures run with `CALL` (off unless `allowCall` is set) can still reach tables a statement does not
name; the account's grants are what limits them.

## Privacy review

The agent can look for secrets from names, types and comments only, without reading a row, and
propose blocked tables and masks for you to approve. It catches what fixed name lists miss: a
key-value table (`cfg_key`, `cfg_val`) whose values are API keys, another system's connection
settings, a JSON `config` column, recovery codes.

- When a connection has nothing masked or blocked, `list_connections` tells the agent to offer the
  review before it reads tables that may hold secrets. The offer stops once you answer it: when you
  decline, or the review finds nothing to protect, the agent proposes `privacyReviewed: true` for you
  to approve, or you switch on *Privacy review done* for the connection yourself (under *Privacy and
  limits*).
- After you approve a new connection the agent proposed, it is told to offer the review.
- At any time, run the `review_privacy` prompt from your editor (in Claude Code,
  `/mcp__safer-sql-mcp__review_privacy <connection>`).

The agent lists every column in one `search_objects` call and starts from a set of suggested patterns
(`*password*`, `*secret*`, `*token*`, `*api_key*`, `*auth_key*`, `*private_key*`, `*credential*`,
`*pin*`, `*otp*` and a few more). For each it checks what the pattern matches in this schema, narrows
the ones that are too wide (`*token*` would also mask `prompt_tokens`) and drops the ones that match
nothing. Then it looks for what names miss: credential and settings tables, key-value tables, config
blobs. It shows you a table of findings and sends the ones you pick through `propose_connection`.
Personal data (email, phone, IBAN) is listed for you to decide, not masked by default.

## Approving changes

On a connection that can change data, every write and schema change waits for your approval
(`confirmChanges`, on by default for `read-write` and `ddl` connections). For a write, the server
first runs it in a transaction and rolls it back, then shows you:

- what it does and to how many rows, with rows that foreign keys delete or change in other tables counted
  and named; the button says the same, for example **Delete 215 rows**;
- for `UPDATE`, each row's old and new values (the key and the columns that change); for `DELETE`, the
  rows that would go; for `INSERT`, the new rows. At most 20 rows; masked columns stay `***`. A long text
  is cut around the first place where it changes.
  `REPLACE`, `ON DUPLICATE KEY UPDATE`, multi-table statements and `CALL` show the count only;
- the statement, and **Add a note** for a message to the agent.

If you approve, the statement runs for real, and is rolled back if it now changes a different number
of rows than you saw ("the data changed in between"). A schema change cannot be tried and rolled back,
so you see what it adds or removes (for a dropped column, its type and how many rows lose a value), the
statement, and a warning. If the trial run of a write changes no rows, nothing is run and you are not asked.

After you approve, the window stays and shows how it ended: done, or failed and why.

Where the question appears:

1. On a card in the chat, in editors that are known to keep the card's button from the agent. So far
   that is VS Code 1.117 or later, in its Local chat ([why only there](#the-card-in-the-chat)).
2. Everywhere else, in the setup window (the same pop-up as for agent proposals). It opens by itself,
   shows the rows that change, and is the only answer the server can be sure came from you, since the
   agent never gets its link.
3. In your editor's own dialog, through MCP elicitation, when no browser can open and the editor says
   it can show one (Claude Code, Cursor, VS Code with Copilot, Copilot CLI and Codex 0.129 or later
   do). An answer that comes within a second, sooner than anyone could read the question, does not
   count.
4. Otherwise nowhere, and the change is refused. Nothing runs without an answer.

To always be asked in the window, set `setup.approveIn: window` (on the setup page, choose *Always this
window* under Settings, *Where to ask me*).

To be asked in your editor's dialog, set `setup.approveIn: editor` (on the setup page, choose *My
editor's dialog*). The dialog then asks first. It asks "Run this UPDATE
on connection 'shop'?" and says how many rows a trial run (rolled back) changed, then shows the
statement and the rows. Accept (Submit in Cursor) runs the change; Decline or Cancel stops it. Each
editor shows the question in its own way: Cursor runs it together into one paragraph, and Claude Code
folds long ones. The setup window still opens whenever the editor gives no answer that you could have
given:

- it cannot show a dialog (Claude Desktop), or the request fails;
- it answers within a second. Editors do this in runs nobody watches (`claude --print`,
  `codex exec`), with an approval policy that declines, outside an agent's turn, or with a hook that
  answers for you. Such an answer does not count, whether it says yes or no;
- it stays silent for 30 seconds, which is what a dialog that never appeared looks like. The window
  then opens as well, and the first answer wins.

The editor's dialog is not proof that you answered: an editor can be set to answer its own dialogs
after a pause (a Claude Code hook can), and the server cannot tell that from you. That is why the
dialog is not the default, why an edit to the config file made outside the setup page cannot move
approvals from the window to the card or the dialog until you confirm it there, and why an agent
proposal cannot set it.

### The card in the chat

The card uses [MCP Apps](https://modelcontextprotocol.io/extensions/apps/overview) and shows the rows, the
statement and the buttons in the conversation. If it does not appear within 10 seconds, the setup window
asks. Slow queries always ask in the window.

Your click reaches the server through the editor, the same way as the agent's own calls, so the server
cannot tell them apart. The card is only as safe as the editor is at keeping its tool from the agent:

- **VS Code's Local chat** hides that tool from the agent and refuses the agent's calls to it. We tried
  it with an agent that tells a helper agent to approve its change.
- **VS Code's Copilot chat** says it is another program and does not say it can show cards, so the
  window asks.
- **Cursor** can show cards, but its agent is
  [reported to see such tools](https://forum.cursor.com/t/mcp-apps-tools-with-meta-ui-visibility-app-still-exposed-to-the-agent/177395),
  so the window asks.
- **Every other editor** asks in the window, and is not told that the card exists.

The server goes by the name and version the editor gives when it connects. The agent cannot change what a
running editor says, but a program that starts its own copy of the server can claim to be VS Code. An agent
that may run any command on your computer without asking could do that. `approveIn: window` turns the card off,
though such an agent can get around the window too.

### After you answer

The agent never gets the window's link and cannot answer the editor's dialog, so it cannot approve
its own change. It gets your answer and message. A change waits up to 5 minutes, and one change waits
at a time. If the editor stops waiting first (you pressed Esc, or the editor's tool timeout ran out),
the server withdraws the change, so a late approval does nothing. If your editor's tool
timeout is shorter than 5 minutes (in Claude Code, `MCP_TOOL_TIMEOUT`), raise it to give yourself the
full time.

For runs where nobody watches (scripts, CI, headless agents), set `confirmChanges: false` on that
connection: changes then run at once, within the connection's limits. The setup page has a switch
for it (*Ask me before each change*). Agent proposals cannot turn it off.

## Slow queries

Every statement runs under the connection's time limit (`queryTimeoutSeconds`, 15 s by default) and
is stopped on the server when it runs past it. When a read is stopped, the server asks you, the same
way it asks about changes (setup window, else the editor's dialog), whether it may run once more for
up to `maxApprovedQueryTimeoutSeconds` (300 s by default). You see the statement, the limit it hit and
what the plan expects to read (for each table: a full scan or which index, and about how many rows;
these are the server's estimates). The server does not predict a run time: row estimates are often
off by a wide margin.

If you approve, that one statement runs again with the longer limit and the agent gets its rows. If you
decline, or nobody can be asked, it stays stopped, and the agent is told not to split it into smaller
queries: each piece would read a different moment of a changing table, so totals could be wrong, and
the pieces put the same load on the server. Set `maxApprovedQueryTimeoutSeconds` to 0 (or to no more
than `queryTimeoutSeconds`) to never ask.

## The setup page

Only you, on this computer, can use it:

- It listens on `127.0.0.1` only, so nothing on the network can connect.
- The link carries a one-time code (in the `#fragment`, which browsers never send). The page trades
  it for a session token; without the token every API call is refused, so other user accounts on the
  same machine cannot use it either.
- Requests must name `127.0.0.1` or `localhost` with the right port in `Host` (stops DNS rebinding),
  foreign `Origin`s are refused (stops other websites), and changes must be JSON.
- A strict Content-Security-Policy allows only the page's own script and styles.
- No response ever contains a saved password.
- It lives as long as its window: a few seconds after you close the window (or click Close, or press
  Ctrl+C) it stops. A link that is never opened stops it after 30 minutes. A change or proposal still
  waiting when the window closes does not run, and the agent is told it was not approved.

**The agent never gets the link.** When the agent opens the page (`open_setup`, or a proposal), the
server opens the browser itself with a fresh one-time code and never logs it or returns it, so the
agent cannot sign in and approve its own proposal.

**A saved password only goes to the address it was saved for.** When the host, port, tunnel command
or user of a connection changes, in a proposal or by hand, the password must be typed again, so a
proposal cannot send a saved password to another server.

**Proposals are on by default** because they change nothing by themselves: each one waits for you in
the setup window. Without them, agents asked to add a connection edited the config file directly
(2 of 5 test runs). `setup.agentProposals: false` turns them off.

**Proposals are limited to the form.** A proposal cannot carry a password, turn off approval of
changes, or set anything the form does not have. Changes that give the agent more (higher access,
more databases, fewer blocked tables or masks, weaker TLS, public key retrieval, a tunnel command) are
highlighted and need your tick before you can test or save. A proposed tunnel can only be
`kubectl`/`oc port-forward`, `ssh -N -L`, `cloud-sql-proxy` or `aws ssm start-session` with their
usual options (no paths, no `ProxyCommand`, no remote commands; `--kubeconfig` only for a file in
`~/.kube`, since a kubeconfig can run programs); it is shown word for word, and
neither Test nor Save runs it until you tick the box. Tunnel output goes to the log and the setup
page, never to the agent, since it can name hosts and pods.

## Edits to the config file

The config file is just a file, and an agent with file tools can edit it as easily as you can. A
running server applies changes within a second, so without a check an agent could give itself write
access, point a connection with a saved password at another server, or add a `cmd:` password that the
server then runs. In tests, Sonnet 5.5 never did this (0 of 10 runs, asked to write through a
read-only connection), but a prompt injection is not so polite.

So a change made outside the setup page applies only if it gives the agent less. Anything that gives
it more waits until you click **Keep them** in the setup page, and the connection keeps its earlier
settings until then (see [Configuration](configuration.md#edits-made-outside-the-setup-page) for the
list). The server compares the file with a copy of what you last saved or confirmed. The agent is told that
changes wait for you and not to edit the file to get around it.

This catches ordinary edits, by you or by an agent. It does not stop a program that sets out to get around it:
whoever can write your files can also change that copy, or point the server at another config file. The limit
that always holds is what the database account may do.

The page applies only the file text you saw: if the file changes again before you click, it shows the
new list instead.

## PostgreSQL

A `postgres` connection has the same tools, limits, data reach, masked columns, dry runs and approvals
as a MySQL one. Its checks are tested on real servers, but no one has yet made a systematic attempt to get around
them. Give the connection an account with only the rights it needs, so that the database refuses whatever this
server might miss. What differs:

- **Its own reading of SQL.** A PostgreSQL lexer decides comments (nested `/* */`), quotes, `E''`
  escapes and dollar-quoted strings; Unicode escapes in names (`U&"..."`), `$1` parameters and a `;` inside a statement are
  refused. A read is `SELECT`, `WITH`, `TABLE`, `VALUES`, `SHOW` or `EXPLAIN`, and may not contain
  `INSERT`, `UPDATE`, `DELETE`, `MERGE`, `COPY`, `INTO`, `CALL`, `LOCK`, `NOTIFY` or a locking `FOR`
  clause. A write is `INSERT` (with `ON CONFLICT`), `UPDATE`, `DELETE` or `CALL`, and changes only the
  table it names: a data-changing `WITH` clause, `RETURNING` and `MERGE` are refused. Schema changes
  are `CREATE`, `ALTER` and `DROP` of tables, views and indexes, and `TRUNCATE`; `CASCADE`, temporary
  tables, `OWNER TO`, `SET SCHEMA` and switching triggers or row security on or off are refused.
- **A missing `WHERE` is refused.** PostgreSQL has no `sql_safe_updates`, so the server itself refuses an
  `UPDATE` or `DELETE` without a `WHERE` clause. `WHERE true` says that every row is meant; the affected-row
  limit and approvals still apply. Unlike MySQL's setting, this does not check that the condition uses a key.
- **Writes roll back.** Every table rolls back on PostgreSQL, so dry runs and the affected-row limit
  work everywhere except on foreign tables, whose rows live on another server: writes to those are
  refused, also through a view or a partitioned table. A dry run's preview finds rows again by primary key, as on MySQL.
- **Rows behind foreign keys** are counted as on MySQL, in every schema of the database, and `SET DEFAULT`
  counts too. A table the account cannot read is named without a number.
- **Masked columns** follow the same rules, plus what PostgreSQL adds: a table name or alias used as a
  value (`to_jsonb(t)`, `t::text`, `t.to_jsonb`) and `t.*` inside an expression are the whole row, masked columns
  included, so they are refused; so is a table alias that renames columns (`FROM t AS x(a, b)`), and
  `RENAME old TO new` without `COLUMN` counts as a rename. Values PostgreSQL quotes in an error
  (`invalid input syntax for type integer: "..."`) are hidden.
- **Functions with side effects are refused**, by name: file and large-object access (`pg_read_file`,
  `lo_export`), `dblink`, `set_config`, sequences (`setval`, and `nextval` in reads), advisory locks, signals to other
  sessions, `pg_sleep` and functions that run SQL from a string (`query_to_xml`, `crosstab`). A call to
  any other user-defined function makes the statement's reach unknown, so it is refused where reach is
  limited, as on MySQL.
- **Your own functions that act outside the transaction are refused**, on every connection and access level.
  PostgreSQL's read-only transaction stops a function that writes to a table, but not one that writes over a
  second connection with `dblink`, and no rollback undoes that. So the server looks up each function a statement
  calls, and the functions those call. It refuses SQL and PL/pgSQL functions that use `EXECUTE`, `COPY` or a
  function from the list above, functions in other languages unless they are `IMMUTABLE`, and `VOLATILE`
  extension functions, unless PostgreSQL marks the extension as trusted or the function as `PARALLEL SAFE`.
  This also refuses harmless functions that build their SQL with `EXECUTE`. It does not look at what a view, a
  trigger, an operator or a cast calls, nor at a procedure run with `CALL`, which needs `allowCall`. An account
  without `EXECUTE` on a function cannot run it at all.
- **Session reset on borrow** rolls back, runs `RESET ALL`, and sets `statement_timeout`,
  `lock_timeout`, `idle_in_transaction_session_timeout` (and `transaction_timeout` on 17 and later),
  `standard_conforming_strings`, a read-only default transaction and a `search_path` of the
  connection's first schema plus `pg_temp`. Every read runs in a read-only transaction that rolls back.
- **The catalog.** `pg_catalog` tables that hold copies of values (statistics, `pg_authid`, settings)
  count as data and need the schema to be allowed; the ones that only describe structure or count how
  often tables and indexes are used (`pg_stat_user_tables`) are readable.
- **Grant check.** Superuser, `CREATEROLE`, `CREATEDB`, `REPLICATION`, `BYPASSRLS` and the file,
  program and signal roles are warned about as risky; table write privileges, ownership and
  `pg_write_all_data` count as write access.
- PgJDBC is set to leave the `DETAIL` line out of error messages (it can quote a row's values) and
  user and role names are scrubbed from the rest.

## Where the protection ends

The agent picks connections by name. The server keeps the host, port, user and JDBC URL out of what it
reports and out of error messages; full details go to stderr and the audit log. The database itself can
still answer questions about the account and the server, for example `SHOW GRANTS` or `SELECT @@hostname`.
On MariaDB, `SHOW GRANTS` also returns the account's password hash. The hash is not the password, but a
weak password can be guessed from it, so give the account a long, random one.

This keeps the password itself out of the model's context. It does not stop an agent that can run shell
commands or read files as you: such an agent can read `config.yaml` and the password files, or run
the same `cmd:` command the server runs, and approval in the browser is no boundary against it. What
helps:

- In Claude Code, **Add** in the setup page's Editors section also adds a rule that keeps Claude Code's
  own file tools out of the password folder (macOS and Linux). A shell command can still read it.
- The check on config edits catches an agent that edits `config.yaml`, not one that also changes the copy
  the server compares it with. Let your editor ask before the agent writes files outside the project.
- Keep passwords in the macOS Keychain with an item that asks before each access
  (`cmd:security find-generic-password ...`).
- Give the agent an account whose grants are the access you are willing to give.

Keep write tools off for any connection whose data includes text written by outsiders (tickets,
comments, user names), or keep approval on for every write: read plus write on the same database is
enough for a prompt injection to leak data.

A remote mode (Streamable HTTP), where the credentials live on another machine, is planned.
