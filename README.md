# safer-sql-mcp

Let your AI agent work with MySQL and MariaDB without handing it the password. It can only read, until
you say otherwise. If you let it change data, it asks you first by default and shows you what would change.

![The agent asks to change three orders. The window shows each row's old and new values, the statement, and the buttons "Don't run it" and "Change 3 rows".](docs/images/approve-change.png)

*What you see with **Ask me before each change** on. It is on by default for every connection that can
change data, and you can turn it off per connection.*

safer-sql-mcp is an [MCP](https://modelcontextprotocol.io) server: a small program that your editor
starts in the background. It works with Claude Code, Cursor, VS Code, GitHub Copilot CLI, Codex, Claude
Desktop and any other MCP client. The server keeps the logins and checks every statement before it runs.

## Why use it

- **Read only by default.** Each database you add is a *connection*, and a new connection can only read.
  The server refuses any statement it does not fully understand. It also refuses reads that can do harm,
  such as `INTO OUTFILE`, which writes a file on the database server, and `SLEEP`, which ties it up.
- **You see a change before it happens.** With **Ask me before each change** on, the server tries the
  write, rolls it back and shows you the result. It runs for real only after you approve it.
  [How it works](#ask-me-before-each-change)
- **The password stays with the server.** The agent picks a connection by its name, and the server logs in
  for it. Passwords you save on the setup page go into files that, on macOS and Linux, only your user
  account can read. On MariaDB, an agent can still read the account's password hash with `SHOW GRANTS`, so
  give that account a long, random password.
- **You choose what stays private.** Rows the agent reads go to your AI tool and its model provider. Under
  **Privacy** on the setup page, you can mask columns such as `password`, or block a table's rows while its
  structure stays visible. Your agent can suggest what to protect from names, types and comments, without
  reading a row. [Details](docs/security.md#data-reach)
- **Tunnels built in.** Reach a database through `kubectl port-forward`, `ssh -L` or `cloud-sql-proxy`.
  The server starts the tunnel when it is needed and stops it when it is idle.

It works with MySQL 8.0 and 8.4, MariaDB 10.11 and 11.4, and
[PostgreSQL 15 and later](docs/configuration.md#postgresql).

**What it does not do:**

- It does not replace a limited database account. It adds checks on top of one.
- It does not stop an agent that can run shell commands or read files as you. Such an agent can read the
  password files and get around the approval.
- It does not make text in your tables safe to follow. If outsiders write the data, such as tickets or
  comments, that text can mislead the agent (prompt injection). Keep such a connection on **Read only**, or
  keep **Ask me before each change** on.

More on [where the protection ends](docs/security.md#where-the-protection-ends).

## Quick start

You need a database and an account to log in with. For anything important, give the agent
[its own account with only the rights it needs](docs/configuration.md#mysql-accounts).

1. **Install it.** Pick **one** of these three options. A and B bring their own Java, so there is
   nothing else to install.

   | Option | Use it if |
   | --- | --- |
   | **A. Homebrew** (recommended) | You are on macOS or Linux and have [Homebrew](https://brew.sh) |
   | **B. Download a bundle** | You are on Windows (not fully tested yet), or on macOS or Linux without Homebrew |
   | **C. Plain jar** | You already run Java 25 or newer and want to use it |

   **Option A. Homebrew.** Run:

   ```bash
   brew install culinablaz/tap/safer-sql-mcp
   ```

   That's all; go to step 2.

   **Option B. Download a bundle.** From the
   [latest release](https://github.com/culinablaz/safer-sql-mcp/releases/latest), download the
   one file for your system:

   | System | File |
   | --- | --- |
   | macOS, Apple silicon | `safer-sql-mcp-<version>-macos-arm64.tar.gz` |
   | macOS, Intel | `safer-sql-mcp-<version>-macos-x64.tar.gz` |
   | Linux, x64 | `safer-sql-mcp-<version>-linux-x64.tar.gz` |
   | Linux, arm64 | `safer-sql-mcp-<version>-linux-arm64.tar.gz` |
   | Windows, x64 | `safer-sql-mcp-<version>-windows-x64.zip` |

   Unpack it into a folder where it can stay, such as `~/tools`: your editors will start it from
   there, so don't leave it in Downloads. On macOS, if the system refuses to run it, clear the download
   mark with `xattr -dr com.apple.quarantine <unpacked folder>`.

   **Option C. Plain jar.** From the same release, download `safer-sql-mcp-<version>.jar` and keep
   it in a folder where it can stay. It needs Java 25 or newer on your `PATH`.

2. **Open the setup page.** In a terminal, run the command for the option you picked in step 1:

   | You installed with | Run |
   | --- | --- |
   | A. Homebrew | `safer-sql-mcp` |
   | B. Bundle, macOS or Linux | `<unpacked folder>/bin/safer-sql-mcp`, for example `~/tools/safer-sql-mcp-<version>-macos-arm64/bin/safer-sql-mcp` |
   | B. Bundle, Windows | `<unpacked folder>\bin\safer-sql-mcp.cmd` |
   | C. Plain jar | `java -jar <path to>/safer-sql-mcp-<version>.jar setup` |

   The setup page opens in its own window, or in a browser tab. The command ends when you close it.

3. **Add a connection.** Click **Add connection** and fill in:
   - **Connection:** a name, host, port, user and password.
   - **Access:** keep **Read only** unless the agent needs to change data.
   - **Databases:** leave it as it is to allow every database the account can see, or pick some.

   Then click **Test and save**.

4. **Add it to your editor.** Under **Editors**, click **Add** next to your editor, then restart it or
   reload its MCP servers. For Claude Code, the box **Skip Claude Code's own permission prompt for this
   server** is ticked by default. Untick it to keep that prompt too. [What it covers](docs/setup.md#editors)

5. **Ask your agent** something like *"What tables are in the shop database?"* If nothing on the
   connection is masked or blocked yet, the agent offers to look for columns that may hold secrets.

## Choose what the agent may do

You set this for each connection, under **Access**:

| Access | What the agent can do |
| --- | --- |
| **Read only** (the default) | Read. Every change is refused, and nobody is asked. |
| **Read and write** | Also `INSERT`, `UPDATE` and `DELETE`. |
| **Change the schema** | Also `CREATE`, `ALTER` and `RENAME`. `DROP` and `TRUNCATE` also need the switch **Allow DROP and TRUNCATE**. Best kept to local databases. |

## Ask me before each change

![The switch "Ask me before each change", turned on, under the access level "Read and write"](docs/images/ask-first.png)

A connection that can change data has this switch, and it is **on** unless you turn it off. While it is on:

1. The agent sends a change. The server tries it and rolls it back.
2. The setup page opens by itself and shows how many rows would change, their old and new values, and the
   statement. In VS Code's Local chat, a card in the conversation shows this instead.
3. You click the button that names the change, such as **Change 3 rows**, or **Don't run it**. You can add
   a note for the agent.
4. If you approved, the change runs for real. If it would now change a different number of rows than you
   saw, it is rolled back.

Good to know:

- If you don't answer within 5 minutes, nothing changes.
- You see up to 20 rows. For a few kinds of statement, such as `REPLACE`, you see only the count.
- A schema change cannot be tried first or undone. You see what it adds or removes.
- The agent never gets the link to the setup page, so it cannot approve its own change there.
- You can answer in your editor instead: choose **My editor's dialog** under **Settings**, **Where to ask me**. That is
  less strict, because an editor can be set to answer by itself. [Details](docs/security.md#approving-changes)

With the switch **off**, changes run at once. An `INSERT`, `UPDATE` or `DELETE` that touches more rows than
the limit (1000 by default) is still rolled back; a schema change is not. This suits local and development
databases.

## Later on

- **Open the setup page again:** ask your agent to *open the safer-sql-mcp setup*, or run the command from step 2.
  Saved changes reach your editors within seconds.
- **Let your agent fill in the form:** tell it, for example, *"add staging through kubectl, namespace
  db-proxy, user dev-user-1"*. The setup page opens with its suggestion, and nothing is saved until you
  check it, type the password and click **Test and save**. A tunnel command also needs your tick.
- **Upgrade,** depending on the option you installed with:
  - **A. Homebrew:** run `brew upgrade safer-sql-mcp`. Your editors keep working.
  - **B. Bundle** or **C. Plain jar:** download the new version, open the setup page from it (step 2), and
    under **Editors** click **Update** next to each editor. Then you can delete the old version.

### Coming from mysql-mcp-server

safer-sql-mcp is the new name of mysql-mcp-server, from version 0.8.0 on. It has its own folder,
`~/.config/safer-sql-mcp`, and leaves the old one, `~/.config/mysql-mcp-server`, alone.

1. Get the new version.
   - **A. Homebrew:** run the command below once. A plain `brew upgrade` can leave you on the old version without
     saying so, because Homebrew asks you to trust a formula by its name.

     ```bash
     brew update && brew upgrade culinablaz/tap/safer-sql-mcp
     ```

   - **B. Bundle** or **C. Plain jar:** download the new version, as in step 1 of the quick start.
2. Open its setup page (step 2 of the quick start) and add your connections again. The page starts empty.
3. Under **Editors**, click **Update** next to each editor, then restart it. The editor now lists the server as
   `safer-sql-mcp`, no longer as `mysql`, and may ask you to allow the tools again.

Until you click **Update**, an editor keeps using your old connections from the old folder. Once every editor is
updated, you can delete that folder.

## What the agent gets

| Tool | What it does |
| --- | --- |
| `list_connections` | Lists your connections, their access, and what is blocked or masked |
| `search_objects` | Finds databases, tables, columns, indexes and routines |
| `describe_table` | Shows one table's columns, keys and indexes |
| `run_query` | Runs one `SELECT`, `SHOW`, `DESCRIBE` or `EXPLAIN` |
| `explain_query` | Shows the query plan |
| `execute_write` | Runs one `INSERT`, `UPDATE` or `DELETE`, if the connection allows it |
| `execute_ddl` | Runs one schema change, if the connection allows it |
| `open_setup` | Opens the setup page on your screen |
| `propose_connection` | Suggests a connection, masks or blocked tables for you to approve |

There is also a `review_privacy` prompt, which looks for columns that may hold secrets.

## Documentation

- [Setup](docs/setup.md): the setup page, each editor, setting it up by hand
- [Configuration](docs/configuration.md): the config file, tunnels, passwords, database accounts, audit log
- [Tools](docs/tools.md): every tool's inputs and results
- [Security design](docs/security.md): each layer, approvals, masks, and where the protection ends
- [Changelog](CHANGELOG.md), [contributing and building from source](CONTRIBUTING.md), and
  [reporting a vulnerability](SECURITY.md)

## Status

Versions before 1.0 may change the config format, and the [changelog](CHANGELOG.md) says when one does. It
is developed on macOS and tested on Linux; for Windows, the tests only check that it starts. It runs on
your computer, over stdio. A remote mode, where the logins live on another machine, is planned.

## License

Apache-2.0. The jar bundles MySQL Connector/J, which is GPLv2 with the Universal FOSS Exception.
