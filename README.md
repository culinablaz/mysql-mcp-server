# mysql-mcp-server

Let your AI agent work with MySQL and MariaDB without handing it the password.

mysql-mcp-server is an [MCP](https://modelcontextprotocol.io) server: a small program your AI coding
tool starts in the background. It gives the agent in Claude Code, Cursor, VS Code, GitHub Copilot CLI,
Codex, Claude Desktop or any other MCP client tools to find tables and read rows, and, only if you allow
it, to change data. The server keeps the logins and checks every statement before it runs.

![The setup page with two connections](docs/images/setup-connections.png)

## Why use it

- **Read only by default.** Each database you add is a *connection*, and a new connection can only
  read. Every statement is read twice, by a MySQL-faithful tokenizer and by a SQL parser, and anything
  they disagree on is refused: stacked statements, `SLEEP`, `INTO OUTFILE`, comments that MySQL would
  run.
- **The agent never sees the password.** It knows each connection by name only: no host, port, user
  or password ever reaches it. Passwords live in files only your user account can read.
- **Changes wait for your approval, if you want them to.** When you let a connection change data, it
  asks you before each change by default, showing the rows it would change, old and new values side by
  side. You can switch this off per connection, for example for a local database. See
  [Approving changes](#approving-changes).
- **Secrets stay out of the chat.** Block a table's rows while its structure stays visible, and mask
  columns like `password` or `api_key`. Your agent can review the schema for you (names and types
  only, never rows) and propose what to protect; nothing changes until you approve.
- **Tunnels built in.** Reach a database through `kubectl port-forward`, `ssh -L` or
  `cloud-sql-proxy`; the server starts the tunnel when needed and stops it when idle.
- **MySQL 8.0 and 8.4, MariaDB 10.11 and 11.4**, detected automatically. PostgreSQL 15 and later
  too, as a beta ([details](docs/configuration.md#postgresql)).

## Quick start

You need a MySQL or MariaDB database and an account to log in with. It is safest to give the agent its
own account with only the grants it needs.

1. **Install it.** Pick **one** of these three options. A and B bring their own Java, so there is
   nothing else to install.

   | Option | Use it if |
   | --- | --- |
   | **A. Homebrew** (recommended) | You are on macOS or Linux and have [Homebrew](https://brew.sh) |
   | **B. Download a bundle** | You are on Windows, or on macOS or Linux without Homebrew |
   | **C. Plain jar** | You already run Java 25 or newer and want to use it |

   **Option A. Homebrew.** Run:

   ```bash
   brew install culinablaz/tap/mysql-mcp-server
   ```

   That's all; go to step 2.

   **Option B. Download a bundle.** From the
   [latest release](https://github.com/culinablaz/mysql-mcp-server/releases/latest), download the
   one file for your system:

   | System | File |
   | --- | --- |
   | macOS, Apple silicon | `mysql-mcp-server-<version>-macos-arm64.tar.gz` |
   | macOS, Intel | `mysql-mcp-server-<version>-macos-x64.tar.gz` |
   | Linux, x64 | `mysql-mcp-server-<version>-linux-x64.tar.gz` |
   | Linux, arm64 | `mysql-mcp-server-<version>-linux-arm64.tar.gz` |
   | Windows, x64 | `mysql-mcp-server-<version>-windows-x64.zip` |

   Unpack it into a folder where it can stay, such as `~/tools`: your editors will start it from
   there, so don't leave it in Downloads. On macOS, if the system refuses to run it, clear the download
   mark with `xattr -dr com.apple.quarantine <unpacked folder>`.

   **Option C. Plain jar.** From the same release, download `mysql-mcp-server-<version>.jar` and keep
   it in a folder where it can stay. It needs Java 25 or newer on your `PATH`.

   To build from source instead, see [CONTRIBUTING.md](CONTRIBUTING.md).

2. **Open the setup page.** In a terminal, run the command for the option you picked in step 1:

   | You installed with | Run |
   | --- | --- |
   | A. Homebrew | `mysql-mcp-server` |
   | B. Bundle, macOS or Linux | `<unpacked folder>/bin/mysql-mcp-server`, for example `~/tools/mysql-mcp-server-<version>-macos-arm64/bin/mysql-mcp-server` |
   | B. Bundle, Windows | `<unpacked folder>\bin\mysql-mcp-server.cmd` |
   | C. Plain jar | `java -jar <path to>/mysql-mcp-server-<version>.jar setup` |

   A small window opens; the command ends when you close it.

3. **Add a connection.** Click **Add connection** and fill in:
   - **Connection:** a name, host, port, user and password.
   - **Access:** what the agent may do. Keep **Read only** unless the agent needs to change data.
   - **Databases:** which databases the agent may use.

   Then click **Test and save**.

4. **Add it to your editor.** Under **Editors**, click **Add** next to your tool, then restart the
   tool or reload its MCP servers.

   ![The Editors section](docs/images/setup-editors.png)

5. **Ask your agent** something like *"What tables are in the shop database?"* While nothing on a
   connection is masked or blocked, the agent offers to review its schema for columns that may hold
   secrets, and proposes what to protect.

The command from step 2 opens the setup page. Your editors run the same command with `serve`, which
is the MCP server itself; step 4 sets that up, so you never need to run it yourself.

## Approving changes

What the agent may do is set per connection, under **Access**:

| Access | What the agent can do |
| --- | --- |
| **Read only** (the default) | Read. Every change is refused, and nobody is asked. |
| **Read and write** | Also `INSERT`, `UPDATE` and `DELETE`. |
| **Change the schema** | Also `CREATE`, `ALTER` and `RENAME`. Best for local databases only. |

A connection that can change data also has the switch **Ask me before each change**. It is **on** by
default:

- **On:** each write and schema change waits for your answer. For a write, the server first runs it and
  rolls it back, then shows you how many rows it changes, each row's old and new values (masked columns
  stay `***`), and the statement. A statement that would change no rows runs without asking.

  ![Approving an UPDATE of three orders: each row's old and new values, and the statement](docs/images/approve-change.png)

  Click the button that says what it does (here **Change 3 rows**) or **Don't run it**, and if you like,
  add a note for the agent. If you approve,
  the change runs for real, and is rolled back if it now changes a different number of rows than you
  saw. The question appears in the setup window, which opens by itself, or, if you turn that on, in
  your editor's own dialog (Claude Code, Cursor, VS Code, Codex, Copilot CLI). Nothing changes without
  your answer, and the agent cannot answer for
  you: it never gets the window's link.
- **Off:** changes run at once, without asking. They still run in a transaction and are limited by
  **Rows one change may touch** (1000 by default). Use this for local and development databases.

The server also asks you when a read runs past its time limit, before running it once more with a
longer one. Details in [docs/security.md](docs/security.md#approving-changes).

## Coming back later

- **Add or change a connection:** ask your agent to *open the MySQL setup*, or run the
  command from step 2 of the quick start again (**Copy command to reopen** in the setup page's sidebar
  copies it). Saved changes reach your editors within seconds, with no restart.
- **Use another editor:** open the setup page and click **Add** next to it. All your editors share
  the same connections.
- **Let the agent fill in the form:** tell it what you know ("add staging through kubectl, ns
  db-proxy, user dev-user-1"). It suggests the connection, tunnel included, and the setup page opens
  with that suggestion. Nothing is saved until you check it, type the password and click **Save**. To
  turn this off, switch off *Let the agent propose connections* under **Settings**.
- **Upgrading:** depends on how you installed in step 1.
  - **A. Homebrew:** run `brew upgrade mysql-mcp-server`. Nothing else: your editors keep working,
    because the command's path stays the same.
  - **B. Bundle** or **C. Plain jar:** download and unpack the new version, open the setup page from it
    (step 2), and under **Editors** click **Update** next to each editor. Then you can delete the old
    version.

## What the agent gets

| Tool | What it does |
| --- | --- |
| `list_connections` | Your connections by name, with their access level and what is blocked or masked |
| `search_objects` | Finds databases, tables, columns, indexes and routines |
| `describe_table` | Columns, keys, indexes and foreign keys of one table |
| `run_query` | Runs one `SELECT`, `SHOW`, `DESCRIBE` or `EXPLAIN`, always rolled back |
| `explain_query` | The query plan |
| `execute_write` | `INSERT`, `UPDATE`, `DELETE`, only on connections that allow writes; asks you first when *Ask me before each change* is on |
| `execute_ddl` | Schema changes, only on connections that allow them; asks you first when *Ask me before each change* is on |
| `open_setup` | Opens the setup page on your screen (the agent never gets its link) |
| `propose_connection` | Suggests a connection, blocked tables or masks, for you to approve |

Plus the `review_privacy` prompt: the agent looks through a connection's schema for secrets and
proposes masks. Details in [docs/tools.md](docs/tools.md).

## How it keeps your data safe

The MySQL account is the real boundary: give the agent an account with only the grants it needs. On
top of it the server forces safe driver settings, allows one statement per call whose type must match
the tool, runs reads in read-only transactions that always roll back, resets every pooled connection,
limits time, rows and response size, blocks the tables and columns you choose, asks you before each
change (unless you switched that off for the connection), and logs every call.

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
