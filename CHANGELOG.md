# Changelog

What changed for people who use the server. Versions before 1.0 may change the config format; when one
does, it says so here.

## Unreleased

### Added

- In VS Code's Local chat, changes now ask for your approval on a card in the conversation. Every other editor, and
  VS Code's Copilot chat, keeps asking in the setup window. To always use the window, set `setup.approveIn: window`
  or choose it under **Settings**, **Where to ask me**.

### Changed

- Each setting in a connection your agent proposes has an **Edit** button, and **Test** tries the connection with
  your edits before you save.
- On every connection page, **Test** is at the bottom next to **Save**, and its result shows right above them.

### Fixed

- A password filled in by a password manager could be ignored: the field showed it, but the page still asked for it.
- When a connection's password comes from a command, an environment variable or a file of your own, the page says that a
  password you type is only used by **Test**. Before, **Save** dropped it without a word.

## 0.9.0 - 2026-12-23

### Added

- PostgreSQL support is no longer a beta. It is tested on versions 15 and 19.
- On PostgreSQL, `SHOW app.tenant`, `SHOW TIME ZONE` and strings with Unicode escapes (`U&'...'`) now work.

### Changed

- Reads are no longer refused because a second SQL parser cannot read them. `SELECT HIGH_PRIORITY ...`, `7 MOD 2`, a
  column called `returning` and much more PostgreSQL syntax now work. SQL that is not valid comes back with the
  database's own syntax error. Writes and schema changes are still read twice.
- When a query mixes columns with different collations, the error tells the agent how to fix the query, and
  `describe_table` shows the table's collation and the columns that differ from it.
- When a connection waits for you because `config.yaml` was edited outside the setup page, the agent is told that
  it is on hold and how you confirm it. Before, it got *Unknown connection*.
- For a connection added outside the setup page, the page now shows its address, what the agent could do, and any
  command that would run on your computer, before you keep it.
- If the server first started without a config, a file written by hand later waits for you, also after a restart.
  Before, the setup page showed nothing to confirm, and a restart accepted the file.
- `--check` says which connections are on hold and no longer connects to them.
- The copy of your confirmed settings is no longer signed. The signature could be forged by a program that writes
  files, so the security docs now say what this check does and does not catch. Your confirmed settings carry over.

### Fixed

- **Masked columns could be read** in some ways, on MySQL and MariaDB: `REPLACE(token, ...)`, `INSERT(token, ...)` and
  `TRUNCATE(token, ...)`, and a query inside `VALUES`. On PostgreSQL: a query inside `VALUES`, `*` after another item
  in a subquery, a table alias that is also a keyword (`FROM users owner`), and columns renamed after a join in
  parentheses. These are refused now, as are `ORDER BY (3)` and `ORDER BY 3 NULLS LAST` next to `*`.
- On PostgreSQL, a query inside `VALUES` could read a blocked table.
- Comparing a column with a converted value, such as `code = CAST(id AS CHAR)`, no longer fails with error 1267
  (*Illegal mix of collations*) on a `utf8mb4` database whose collation is not the server's default. Connections now
  use the collation of their database.

### Security

- On PostgreSQL, a read-only connection could change data by calling an existing function that writes over a
  second connection, for example with `dblink`. Functions that can act outside the transaction are now refused, in
  reads, writes, dry runs and schema changes. Functions that run SQL built with `EXECUTE` are refused too, even
  harmless ones. See [docs/security.md](docs/security.md#postgresql).
- More built-in PostgreSQL maintenance functions are refused by name, for example `pg_restore_relation_stats`.

## 0.8.0 - 2026-12-23

### Changed

- The server is now called **safer-sql-mcp**; before, it was mysql-mcp-server. The command, the downloads, the
  Homebrew formula and the repository have the new name.
  - With Homebrew, run `brew update && brew upgrade culinablaz/tap/safer-sql-mcp` once. A plain `brew upgrade` can
    leave you on the old version without saying so.
  - The setup page now keeps your connections and passwords in `~/.config/safer-sql-mcp`, and starts empty there.
    Add your connections again, then click **Update** next to each editor under **Editors**.
  - The old folder, `~/.config/mysql-mcp-server`, is not moved or changed. An editor you have not updated yet
    names its config file there and keeps using it. The old `mysql-mcp-server` command from Homebrew still works too.
  - New audit entries go to `~/.local/state/safer-sql-mcp`, unless your config names another file.
- Editors now list the server as `safer-sql-mcp` instead of `mysql`, since it also works with PostgreSQL. **Update**
  replaces the old entry. Restart the editor afterwards, and allow the tools again if it asks. Rules you wrote
  yourself for `mcp__mysql__...` need the new name.

## 0.7.0 - 2026-12-22

### Added

- A password written in `config.yaml` as plain text can be moved to its own file with one click.

### Changed

- The setup page has a new design. Each connection has one page in place of the details panel and the four-step
  dialog, *Ask me before each change* stands out, and the list shows with the marks R, W and S what runs at once
  and what asks you first.
- The approval window shows only the request, always in the same order: what changes, what happens if you run it,
  the rows, the statement. The button says what it does, for example "Delete 215 rows", with rows deleted through
  foreign keys counted. After you approve, the window shows whether the change was saved or why it failed.
- Approving a schema change shows what it adds or removes, for example a dropped column's type and how many rows
  lose a value. Approving a longer read shows how each table is read and about how many rows.
- In an approval, long values are cut around the first place where they change, so a change deep in a long text is
  visible, and an `INSERT` that gives its own keys shows its new rows.

## 0.6.0 - 2026-12-22

### Added

- PostgreSQL 15 and later, as a beta: set `type: postgres` on a connection, with a database account that
  has only the rights it needs. Reads, writes (with dry runs, previews, the affected-row limit and
  approvals), schema changes, masked columns, `EXPLAIN`, `describe_table`, `search_objects` and the grant
  check work as for MySQL. The setup page has a database type choice in a connection's first step, and your
  agent can propose PostgreSQL connections. See [docs/configuration.md](docs/configuration.md#postgresql).

### Security

- Rows deleted or changed in other tables through foreign keys (`ON DELETE CASCADE` and the like) now count
  towards the affected-row limit, and the result and the approval request name them. Before, a delete that took
  900 child rows with it reported one row.
- `ALTER TABLE ... ENGINE=` to an engine that can lose the rows, such as BLACKHOLE or MEMORY, needs `allowDrop`.
- Invisible characters that change the direction of text are refused outside string literals, and written out in
  the approval request, so a statement cannot look like another one.

### Changed

- When a write changes more rows than the connection's `maxAffectedRows`, the agent is now told to ask
  you instead of splitting the change into smaller writes. The old message said to narrow the `WHERE`
  clause, and some agents took that as advice to split. This is guidance for the agent: the limit
  itself still counts each write separately.

### Fixed

- After a read hit the time limit, the next query could fail with "Query execution was interrupted" (error 1317).
  The database driver's own timeout was set to the same second, and its stop command could arrive late and hit the
  next query. It now waits 2 seconds longer, so the server's limit ends the read first.

## 0.5.2 - 2026-12-22

### Security

- A write you rejected, and a dry run, could stay in a table that cannot roll back (MyISAM, Aria) when the
  statement reached it through a view or an alias (`DELETE m FROM t AS m ...`). Such writes are now
  refused, as they already were when the statement named the table. InnoDB tables were not affected.
  A write through a view now needs an account that can see the view's definition (`SHOW VIEW`) and its
  tables. If a trigger or procedure changes such a table, the agent is told that part was not undone.
- The same aliases let an account with rights on the `mysql` schema change it. That is refused now.
- A masked column could be read where a word in the statement was taken for the start of a table list:
  `TRIM('x' FROM token)`, `EXTRACT(YEAR FROM born)`, `SELECT STRAIGHT_JOIN token`, after a column whose name
  contains "join" (`SELECT joined_at, token`), and in an expression after a subquery. `TABLE t ORDER BY 3`
  could sort by one. All are refused now.
- `SHOW ... WHERE` with a subquery could read masked columns, and on MySQL rows of blocked tables, on any
  connection. It is refused on connections that limit databases, tables or columns.
- A stored function could be called on such a connection by writing its name with an accent
  (`gét_token` runs `get_token`). That is refused too.

## 0.5.1 - 2026-12-21

The first release with these changes: 0.5.0 was tagged but never published.

### Changed

- Changes and longer runs ask for your approval in the setup window again by default. It opens by
  itself, shows the rows that change, and looks the same whatever editor you use; editors each show
  the question in their own way (Cursor as one paragraph, Claude Code folded). This applies to existing
  config files too, unless they say `approveIn: editor`. To be asked in your editor first, set
  `setup.approveIn: editor` (on the setup page, turn on *Approve changes in my editor*); the window
  then stays the fallback, as in 0.4.0. Setting it from outside the setup page waits for your
  confirmation there. See [docs/security.md](docs/security.md#approving-changes).
- The approval question in an editor's dialog is easier to read, above all in Cursor, which runs
  the text together into one paragraph. It now leads with the decision and the effect ("Run this
  INSERT on connection 'shop'? A trial run, rolled back, added 1 row."), then the statement, then the
  rows one sentence each, and ends with wording that fits both Accept/Decline and Submit/Cancel. The
  note on why no rows can be shown (such as a table with no AUTO_INCREMENT column) is left out.
- Closing the dialog without an answer (Cancel in Cursor) now tells the agent the change was not
  approved, rather than that nobody answered.

## 0.4.1 - 2026-12-21

### Fixed

- A connection you add, or give more access, while your editor is running can now be used at once in
  every editor. Before, the write and schema tools appeared only once a connection allowed them, and
  the tools listed the connection names. Editors that never reread the tool list during a session,
  such as Cursor, kept the old list, so the agent saw no write tool and only the old names until you
  restarted the editor.

### Changed

- The database tools are now always listed, and `connection` is a plain name from
  `list_connections` instead of a fixed list. Each connection's access is checked when a tool is
  called: a write on a read-only connection is refused before anything runs, as it was before when
  named directly. See [docs/tools.md](docs/tools.md#which-tools-appear).
- The `setup` command's link line is shorter: it no longer says only this computer can reach the link.

## 0.4.0 - 2026-12-21

### Changed

- Changes and longer runs now ask for your approval in your editor's own dialog first, instead of
  opening the setup window. The window still opens whenever the editor gives no answer you could have
  given: it cannot show a dialog, it answers within a second (as editors do in unattended runs or with
  an approval policy that declines), or it stays silent for 30 seconds. An answer that comes within a
  second never counts, so on a machine without a browser an editor that answers by itself gets the
  change refused. This applies to existing config files too.
- To keep answering in the setup window, which is the only answer the server can be sure came from
  you, set `setup.approveIn: window` (on the setup page, turn off *Approve changes in my editor*).
  Moving back to the editor from outside the setup page waits for your confirmation there. See
  [docs/security.md](docs/security.md#approving-changes).
- A write now asks you once, not twice, in Claude Code. Where its box is ticked on the setup page, Claude
  Code also lets the write tools run without its own prompt while every connection that can change data
  asks you before each change; the server's question, with the rows, is the one you answer. Turning
  that off for a connection brings Claude Code's prompt back. Takes effect the next time you save on the
  setup page.
- A higher `queryTimeoutSeconds` edited into the config file outside the setup page now waits for your
  confirmation (it would let a read run that long without asking you), and so does a higher
  `maxAffectedRows` on a connection whose changes run without asking.
- The access badge reads *Read, write & schema* instead of *Read, write & DDL*.

### Fixed

- A question in the editor's dialog now waits for you as long as the change does (5 minutes). The server
  gave up on it after 10 seconds, so an answer that took longer was lost: the change was refused, or with
  a browser the setup window opened while the dialog was still on screen.

## 0.3.0 - 2026-12-21

### Security

- A connection that blocks tables, masks columns or limits `schemas` now refuses calls to stored
  functions, which could read a blocked table without the statement naming it
  (`SELECT app.get_token(42)`). Built-in functions and connections without such settings are not
  affected.
- On a connection with masked columns, the values MySQL and MariaDB quote in their error messages
  (`Duplicate entry '...'`, `Incorrect integer value: '...'`) are replaced by `***`. Such a message could
  quote a masked value after a statement that never named the column.
- On a connection with masked columns, `ALTER TABLE ... RENAME COLUMN` and `CHANGE` are refused when the
  column's new name is no longer masked, which would have shown its values.

### Changed

- The Codex entry the setup page writes now sets `tool_timeout_sec` and `startup_timeout_sec`. Codex
  stopped waiting after 60 seconds, which cut off a change waiting for your approval. The Editors section
  marks Codex entries added before as *update it*.
- The server instructions lead with how to find and query tables, so clients that read only their start
  (Codex reads 512 characters) get the important part. Refusals that only a connection setting can lift
  now say that the user changes it in the setup page, and a few others say what to write instead.
- Connections take an optional `type` (default `mysql`; `mariadb` means the same). Nothing changes for
  existing configs. Inside, everything that differs between databases and versions now goes through one
  driver per database family and a table of version quirks, the groundwork for other databases. On MySQL
  before 8.0.16 `explain_query` now returns the classic plan instead of failing on `FORMAT=TREE`.
- Every connection's grants are checked, not only read-only ones. A read-only connection whose account can
  write still works, with a warning (`requireReadOnlyGrants: true` refuses it, as before). An account with `FILE`, `SUPER`,
  `PROCESS`, routine privileges, `EXECUTE`, `GRANT OPTION`, `CREATE USER` or `ALL PRIVILEGES` gets a warning
  in the log, and **Test** on the setup page shows badges for what the account can do.
- `mysql-mcp-server` run in a terminal opens the setup page; run by an editor, it is the MCP server as
  before. `setup` and `serve` name the one you want, and `--ui` still works. Editors added from the setup
  page now run `serve`; the Editors section marks ones added before as *update it*, though they keep
  working as they are.
- The setup page stops when you close its window, a few seconds later, for `--ui` and for the page the
  agent opens. Before, it ran until you clicked Close or for 30 minutes. A change or proposal still waiting
  for your answer when you close the window does not run, and the agent is told nobody answered.

## 0.2.1 - 2026-12-20

The first release with downloads since 0.1.0; the 0.2.0 tag was never published.

### Changed

- **No Java to install.** Each release now has a bundle per system (macOS and Linux on arm64 and x64,
  Windows x64) that carries its own trimmed Java runtime. The Homebrew formula installs that bundle and has
  no dependencies, where it used to pull in `openjdk@21` and 27 libraries with it. After `brew upgrade`,
  `brew autoremove` removes those if nothing else uses them. Editors keep working: the command they run
  has not moved.
- The server is built for Java 25. This only matters if you run the plain jar with your own Java, which
  now has to be 25 or newer.
- Updated the MCP SDK to 2.2.1.

- A config file that does not load no longer stops the server at startup. It starts without connections,
  the agent is told and can open the setup page, and the file is applied once it loads. `--check` still
  exits with 78.
- A password that cannot be read leaves out only its own connection, which `list_connections` names.
- The audit log is rotated at 10 MB, with three older files kept.

- `SECURITY.md` and the security design page say plainly that the database account's grants are the
  access control and the server's checks are a safeguard on top.

### Added

- `privacyReviewed` on a connection, and *Privacy review done* in the setup page: stops the agent from
  offering a privacy review in every chat while nothing is masked or blocked. The agent can propose it
  when you decline the review.

## 0.1.0 - 2026-12-19

First release.

- Guarded MySQL 8.0/8.4 and MariaDB 10.11/11.4 access for MCP clients over stdio: `list_connections`,
  `search_objects`, `describe_table`, `run_query`, `explain_query`, `execute_write`, `execute_ddl`.
- Read-only by default; every statement checked by a MySQL-faithful lexer and a SQL parser.
- Blocked tables, masked columns, and a privacy review that works from names and types only.
- Approval of every change with a before and after preview.
- Setup page for connections, passwords and editors (Claude Code, Cursor, VS Code, GitHub Copilot CLI,
  Codex, Claude Desktop); agent proposals the user approves.
- Tunnels through `kubectl port-forward`, `ssh -L` and `cloud-sql-proxy`.
- Config edits made outside the setup page cannot widen access without confirmation.
- Releases from tags and a Homebrew formula (`brew install culinablaz/tap/mysql-mcp-server`).
