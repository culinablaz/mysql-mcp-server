# mysql-mcp-server

Let your AI agent work with MySQL and MariaDB without handing it the password.

mysql-mcp-server is an [MCP](https://modelcontextprotocol.io) server in a single Java jar. Your agent
(Claude Code, Cursor, VS Code, GitHub Copilot CLI, Codex, Claude Desktop, or any MCP client) gets tools
to find tables, read rows and, where you allow it, change data. The server keeps the logins, checks
every statement before it runs, and asks you before anything changes.

![The setup page with two connections](docs/images/setup-connections.png)

## Why use it

- **Read-only unless you say otherwise.** A connection can only read until you give it more. Every
  statement is read twice, by a MySQL-faithful tokenizer and by a SQL parser, and anything they
  disagree on is refused: stacked statements, `SLEEP`, `INTO OUTFILE`, comments that MySQL would run.
- **The agent never sees the password.** It knows each connection by name only: no host, port, user
  or password ever reaches it. Passwords live in files only your user account can read.
- **You approve every change.** Before a write runs, you see the rows it changes, old and new values
  side by side, and say yes or no.
- **Secrets stay out of the chat.** Block a table's rows while its structure stays visible, and mask
  columns like `password` or `api_key`. Your agent can review the schema for you (names and types
  only, never rows) and propose what to protect; you approve.
- **Tunnels built in.** Reach a database through `kubectl port-forward`, `ssh -L` or
  `cloud-sql-proxy`; the server starts the tunnel when needed and stops it when idle.
- **MySQL 8.0 and 8.4, MariaDB 10.11 and 11.4**, detected automatically.

## You approve every change

On a connection that can change data, every write and schema change waits for you. The server first
runs the change and rolls it back, then shows you what it would do:

![Approving an UPDATE: the statement, one row changed, status pending to paid](docs/images/approve-change.png)

- the statement, and how many rows it changes;
- each row's old and new values (masked columns stay `***`);
- a box for a message to the agent.

Click **Run it** or **Don't run it**. If you approve, the change runs for real, and it is rolled back if
it now changes a different number of rows than you saw. The question appears in your editor's own
dialog (Claude Code, Cursor, VS Code, Codex, Copilot CLI) or in this window. Nothing changes without
an answer, and the agent cannot give one: it never gets the window's link.

For a local or development database, switch off *Ask me before each change* on that connection, and
changes run at once. Read-only connections refuse every change. See
[docs/security.md](docs/security.md#approving-changes).

## Quick start

1. **Install it.** It brings its own Java, so there is nothing else to install. With
   [Homebrew](https://brew.sh) (macOS and Linux):

   ```bash
   brew install culinablaz/tap/mysql-mcp-server
   ```

   Without Homebrew, or on Windows, download the bundle for your system from the
   [latest release](https://github.com/culinablaz/mysql-mcp-server/releases/latest)
   (`mysql-mcp-server-<version>-macos-arm64.tar.gz`, `-macos-x64`, `-linux-x64`, `-linux-arm64`, or
   `-windows-x64.zip`) and unpack it somewhere it can stay, such as `~/tools`, since your editors will
   start it from there. The command is `bin/mysql-mcp-server` in the unpacked folder
   (`bin\mysql-mcp-server.cmd` on Windows). If macOS refuses to run a bundle you downloaded with a
   browser, clear the download mark with `xattr -dr com.apple.quarantine <unpacked folder>`.

   If you would rather use your own Java (25 or newer), the release also has the plain
   `mysql-mcp-server-<version>.jar`. To build from source, see [CONTRIBUTING.md](CONTRIBUTING.md).

2. **Open the setup page:**

   ```bash
   mysql-mcp-server
   ```

   With an unpacked bundle, run it by its path, for example
   `~/tools/mysql-mcp-server-<version>-macos-arm64/bin/mysql-mcp-server`. A small window opens, and
   the command ends when you close it.
   (Run in a terminal, the command opens the setup page; editors run `mysql-mcp-server serve`, the MCP
   server itself. `mysql-mcp-server setup` opens the page from a script too.)
   Click **Add connection**, fill in the host, user and password, click **Test**, then follow the steps
   and **Save**.

3. **Add it to your editor.** Under **Editors**, click **Add** next to your tool, then restart the
   tool or reload its MCP servers.

   ![The Editors section](docs/images/setup-editors.png)

4. **Ask your agent** something like *"What tables are in the shop database?"* While nothing on a
   connection is masked or blocked, the agent offers to review its schema for columns that may hold
   secrets, and proposes what to protect.

## Coming back later

- **Add or change a connection:** ask your agent to *open the MySQL setup*, or run
  `mysql-mcp-server` again (hover *this command* at the bottom of the sidebar to see
  it). Saved changes reach your editors within seconds: no restart, and nothing to set up in the
  editor again.
- **Use another editor:** open the setup page and click **Add** next to it. All your editors share
  the same jar and the same connections.
- **Or let the agent fill in the form:** tell it what you know ("add staging through kubectl, ns
  db-proxy, user dev-user-1"). It suggests the connection, tunnel included; the page opens with that
  suggestion, and nothing is saved until you check it, type the password and save. To turn this off,
  switch off *Connection proposals* under **Settings**.
- **Upgrading.** With Homebrew, `brew upgrade mysql-mcp-server` is all it takes: editors run the
  `mysql-mcp-server` command, whose path stays the same. With a jar you replaced or moved, open the setup
  page from the new jar; the Editors section marks your editors "update it"; click **Update**.

## What the agent gets

| Tool | What it does |
| --- | --- |
| `list_connections` | Your connections by name, with their access level and what is blocked or masked |
| `search_objects` | Finds databases, tables, columns, indexes and routines |
| `describe_table` | Columns, keys, indexes and foreign keys of one table |
| `run_query` | Runs one `SELECT`, `SHOW`, `DESCRIBE` or `EXPLAIN`, always rolled back |
| `explain_query` | The query plan |
| `execute_write` | `INSERT`, `UPDATE`, `DELETE`, only on connections that allow writes; you approve each change |
| `execute_ddl` | Schema changes, only on connections that allow them |
| `open_setup` | Opens the setup page on your screen (the agent never gets its link) |
| `propose_connection` | Suggests a connection, blocked tables or masks, for you to approve |

Plus the `review_privacy` prompt: the agent looks through a connection's schema for secrets and
proposes masks. Details in [docs/tools.md](docs/tools.md).

## How it keeps your data safe

The MySQL account is the real boundary: give the agent an account with only the grants it needs. On
top of it the server forces safe driver settings, allows one statement per call whose type must match
the tool, runs reads in read-only transactions that always roll back, resets every pooled connection,
limits time, rows and response size, blocks the tables and columns you choose, asks you before every
change, and logs every call.

It does not stop an agent that can read your files or run shell commands as you: such an agent can
read the config and password files directly. [docs/security.md](docs/security.md) explains each layer,
the design choices behind them, and where the protection ends.

## Documentation

- [Setup](docs/setup.md): the setup page, each editor, setting it up by hand, agent proposals
- [Configuration](docs/configuration.md): the config file, tunnels, password references, MySQL accounts,
  audit log, command-line flags
- [Tools](docs/tools.md): every tool's inputs and results
- [Security design](docs/security.md): the layers, the statement policy, masks, approvals, limits
- [Changelog](CHANGELOG.md): what changed in each version
- [Contributing](CONTRIBUTING.md): reporting, building, and the rules every change must keep
- [Reporting a vulnerability](SECURITY.md)

## Status

A local server over stdio (MCP 2025-11-25, official MCP Java SDK 2.1, no framework). A remote mode
over Streamable HTTP, where the credentials live on another machine, is planned. It is developed on macOS
and tested on Linux; Windows is untested. Versions before 1.0 may change the config format, and the
[changelog](CHANGELOG.md) says when one does. To build and run the full test suite (it starts MySQL and
MariaDB with Testcontainers when Docker is available):

```bash
./mvnw -q verify
```

## License

Apache-2.0. The jar bundles MySQL Connector/J, which is GPLv2 with the Universal FOSS Exception.
