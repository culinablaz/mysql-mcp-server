# Setup

Everything about getting the server into your editor and managing connections: the setup page, each
editor, and what the agent can do for you.

## The setup page

```bash
safer-sql-mcp
```

(With a downloaded bundle instead of Homebrew, run `bin/safer-sql-mcp` in the unpacked folder, or
`bin\safer-sql-mcp.cmd` on Windows. With the plain jar: `java -jar safer-sql-mcp.jar setup`.)

Run in a terminal with no command, it opens this page; run by an editor, whose stdin and stdout are
pipes, it is the MCP server. `setup` and `serve` say which one you want, whoever runs it: editors added
from the page run `serve`, and `--ui` still works as another name for `setup`.

![The Connections page: "local" can write and asks first, "production" is read only with two masked columns and one blocked table](images/setup-connections.png)

The page has a sidebar with three sections:

- **Connections:** what each connection reaches, what the agent may do there, and the result of the last
  test. The marks **R**, **W** and **S** stand for read, write and schema: filled runs at once, dashed asks
  you first, grey is not allowed. Click a connection to open its page. **Add connection** opens the same
  page empty. It has these sections:
  - *Connection:* name, database type, host and port or a tunnel command, user and password. **Test**,
    next to **Save**, checks them without saving.
  - *Access:* Read only, Read and write, or Change the schema, and **Ask me before each change**.
  - *Databases* (for PostgreSQL, *Schemas*): all the account can see, or only the ones you pick.
  - *Privacy:* masked columns and blocked tables.
  - *Limits:* for this connection only, in place of the ones under Settings.
- **Editors:** add the server to the AI tools on this computer, or remove it, or copy the setup.
- **Settings:** whether the agent may propose connections, the audit log, and the limits for every
  connection.

When your agent waits for you to approve a change, the window shows only that request (see
[Approving changes](security.md#approving-changes)).

The page follows your system's light or dark mode. Its components ([Web Awesome](https://webawesome.com),
MIT), icons ([Font Awesome Free](https://fontawesome.com)) and typeface
([IBM Plex](https://github.com/IBM/plex), OFL) are served from the jar, so it loads nothing from the
internet.

It writes the same `config.yaml` you can edit by hand ([configuration.md](configuration.md)).

**Its own window.** When Chrome, Edge, Chromium or Brave is installed (Edge comes with Windows), the
page opens in that browser's app mode: a small window of its own without tabs or an address bar.
Otherwise it opens in a tab of your default browser. Set `BROWSER` to choose the command yourself.
Closing the window stops the page a few seconds later (a reload keeps it running), and so does **Close
setup** at the bottom of the sidebar. `--no-browser` only prints the link;
`--ui-port <n>` picks the port.

**Passwords.** *On this computer*, the default, puts each password in its own file,
`~/.config/safer-sql-mcp/secrets/<name>`, readable only by your user account (on Windows, with the
rights of that folder), and the config refers to it with `file:`. Keeping passwords out of `config.yaml` means the config is safe to show or paste.
The page never sends a saved password back to the browser. Renaming a connection moves
its password without retyping. If `config.yaml` holds a password as plain text, the page says so at the top,
and **Move it to its own file** fixes it. Under *Password storage and encryption* you can
instead read it from an environment variable, or choose *No password*.

**Changes apply without a restart.** Your editor's running server picks up a saved change within two
seconds.

How the page keeps others out is in [security.md](security.md#the-setup-page).

## Coming back later

You do not need the terminal again:

- **Ask your agent** to *open the safer-sql-mcp setup*. Its `open_setup` tool opens the page in a window on
  your screen. The agent never gets the page's link.
- **Or run the same command.** **Copy command to reopen** at the bottom of the sidebar copies it.

Every editor you added uses the same jar and the same `config.yaml`, so a connection you add shows up
in all of them, with no editor setup to redo.

If `config.yaml` was edited outside the page in a way that gives the agent more (a new connection,
higher access, fewer masks, and so on), the page says so at the top, and **Look at them** lists each one.
**Keep them** if you made them or asked your agent to; **Undo them** puts back what you last saved here. Until you choose, they do not take effect
and the page cannot save. See [Configuration](configuration.md#edits-made-outside-the-setup-page).

Installed with Homebrew, editors run the `safer-sql-mcp` command, so `brew upgrade` needs nothing
else. After you unpack a newer bundle, or move one, open the page from the new one. The Editors section
shows **Update** next to editors that still point to the old one, or to a jar after you switched to a
bundle or Homebrew.

Editors set up when the server was called mysql-mcp-server list it as `mysql` and show **Update** too. They keep
using the config file they were given until you click it. **Update** replaces that entry with `safer-sql-mcp` and the
config file this page shows, so add your connections here first.

## Editors

![The Editors page: Claude Code, Cursor, VS Code and Codex, each with an Add button](images/setup-editors.png)

**Add** under Editors writes the server into the tool's own settings with an absolute path, so tools
started from the Dock or Start menu (which do not see your shell's PATH) still find it. Installed with
Homebrew, that is the `safer-sql-mcp` command in Homebrew's `bin` folder; from an unpacked bundle, the
bundle's `bin/safer-sql-mcp` (on Windows, the bundle's own `java.exe` and jar). With the plain jar it
is the `java` that runs the page and the jar; a Homebrew-installed Java is written by its `opt` path,
which stays the same when `brew upgrade` installs a newer Java. Then restart the tool, or reload its MCP servers.

| Tool | Where **Add** writes |
| --- | --- |
| Claude Code | `claude mcp add -s user safer-sql-mcp -- …` (your user settings, every project) |
| Cursor | `~/.cursor/mcp.json` |
| VS Code (GitHub Copilot) | `mcp.json` in your VS Code user folder (`~/Library/Application Support/Code/User`, `%APPDATA%\Code\User`, `~/.config/Code/User`) |
| GitHub Copilot CLI | `~/.copilot/mcp-config.json` (or `$COPILOT_HOME`) |
| Codex | `[mcp_servers.safer-sql-mcp]` in `~/.codex/config.toml` (or `$CODEX_HOME`) |
| Claude Desktop | `claude_desktop_config.json` in Claude's folder (`~/Library/Application Support/Claude`, `%APPDATA%\Claude`, `~/.config/Claude`) |

- Other servers and settings in those files stay as they are, and the previous version is kept as
  `<file>.bak`. A file that is not valid JSON is left alone, and so is a Codex file that lists servers
  in a form the page cannot edit line by line (dotted keys or inline tables).
- A different server already called `safer-sql-mcp` is never replaced without asking: the row says so and the
  button reads **Replace**.
- **Set it up by hand** shows exactly what would be written, so you can do it yourself. **Another tool**
  has the plain command for any other MCP client (stdio transport).
- The page has to run from the jar to add itself; run from the build classes, it only shows the
  command.

**Claude Code** gets a little more when its box is ticked (on by default):

- the read tools and the setup tools (`list_connections`, `search_objects`, `describe_table`,
  `run_query`, `explain_query`, `open_setup`, `propose_connection`) may run without asking;
- the write tools (`execute_write`, `execute_ddl`) may too, while every connection that can change data
  has *Ask me before each change* on: the server then asks you itself, with the rows before and after,
  so Claude Code's own prompt would only ask a second time. When you turn that switch off for a
  connection, the page takes these two rules out again, and Claude Code asks before every write;
- a deny rule keeps Claude Code's own file tools out of the password folder (macOS and Linux).

Both go into `~/.claude/settings.json` under `permissions`, and **Remove** takes out only these
entries.

### By hand

Installed with Homebrew, the entry is just the command and the config file:

```json
{
  "mcpServers": {
    "safer-sql-mcp": {
      "command": "/opt/homebrew/bin/safer-sql-mcp",
      "args": ["serve", "--config", "/path/to/.config/safer-sql-mcp/config.yaml"]
    }
  }
}
```

(`brew --prefix` gives the folder: `/opt/homebrew` on Apple silicon, `/usr/local` on Intel Macs,
`/home/linuxbrew/.linuxbrew` on Linux.) An unpacked bundle is the same with the path of its
`bin/safer-sql-mcp` as the command. With the plain jar, the entry each tool needs, with your own
paths:

```json
{
  "mcpServers": {
    "safer-sql-mcp": {
      "command": "/path/to/java",
      "args": ["-Xmx64m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
               "-jar", "/path/to/safer-sql-mcp.jar", "serve",
               "--config", "/path/to/.config/safer-sql-mcp/config.yaml"]
    }
  }
}
```

- **Cursor** and **Claude Desktop:** exactly this.
- **VS Code:** the key is `servers` instead of `mcpServers`, and the entry has `"type": "stdio"`.
- **GitHub Copilot CLI:** the entry has `"type": "local"` and `"tools": ["*"]`.
- **Codex:**

  ```toml
  [mcp_servers.safer-sql-mcp]
  command = "/path/to/java"
  args = ["-Xmx64m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-jar", "/path/to/safer-sql-mcp.jar", "serve", "--config", "/path/to/config.yaml"]
  startup_timeout_sec = 30
  tool_timeout_sec = 3960
  ```

  Codex otherwise stops waiting for a call after 60 seconds, which would cut off a change waiting for
  your approval or a longer run you approved. The server bounds every call itself.

- **Claude Code:**

  ```bash
  claude mcp add -s user safer-sql-mcp -- java -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -jar /path/to/safer-sql-mcp.jar serve --config /path/to/config.yaml
  ```

## Let the agent help

**Opening the page.** `open_setup` is always available, also before there is a config file: the
server then starts without connections, offers only `list_connections`, `open_setup` and
`propose_connection`, and gains the other tools as soon as you save a connection. On a machine without a browser (Linux without a
graphical session), the tool says so and the agent asks you to run `safer-sql-mcp` in a terminal.

**Proposing a connection.** Unless you turn off *Let the agent propose connections* under Settings
(`setup.agentProposals: false`), `propose_connection` lets the agent fill in a connection for you:
host, port or a tunnel command, user, database, access, databases, blocked tables, masked columns and
TLS. The page opens with a list of what would change and the agent's reason, marked as unchecked. Changes that give the agent more are highlighted and need your tick. **Edit** beside a setting
changes it before you save, and **Test** tries the connection with your edits. Nothing is saved
until you type the password and save; **Reject** tells the agent no.

The tool waits up to three minutes for your answer, then tells the agent to check `list_connections`
later; the proposal stays open for 15 minutes. A new proposal replaces the previous one. The window
opened for a proposal closes itself once you have saved or rejected it.

What a proposal cannot do (carry a password, turn off approval of changes, run a tunnel before you
tick it) is in [security.md](security.md#the-setup-page). With proposals off, `open_setup` opens an
empty form and tells the agent to give you the values to type.

**When something does not take effect.** If the config file is changed by hand and no longer loads,
the server keeps the connections it had and `list_connections` tells the agent so, without the
details; the reason is in the server's log. A file that does not load when the server starts gives a
server without connections that says the same, so your agent can still open the setup page; fix the
file and the connections appear without a restart. After replacing the jar, restart the server in each
editor (or reload its MCP servers) to run the new one.

**Reviewing the schema for secrets.** Once a connection works, the agent offers to look for columns
and tables that may hold secrets, from names and types only, and to propose masks and blocked tables.
See [security.md](security.md#privacy-review).
