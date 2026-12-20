# Changelog

What changed for people who use the server. Versions before 1.0 may change the config format; when one
does, it says so here.

## Unreleased

### Changed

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
