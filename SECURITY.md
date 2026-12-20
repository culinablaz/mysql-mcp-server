# Security

mysql-mcp-server stands between an AI agent and your databases, so reports of ways around its checks are
welcome and handled first.

## Reporting a vulnerability

Please do not open a public issue. Use GitHub's private reporting instead: on this repository, open the
**Security** tab and click **Report a vulnerability**
([direct link](https://github.com/culinablaz/mysql-mcp-server/security/advisories/new)). Only the maintainer
sees the report.

It helps to include:

- the version (`mysql-mcp-server --version`) and the database server and version;
- the connection's settings that matter (`access`, `schemas`, `denyTableData`, `maskColumns`), without hosts
  or passwords;
- the statement or steps, and what the agent got that it should not have.

You get an answer within a week. A fix is released as a new version, and the advisory is published with
credit to you unless you prefer otherwise.

## What counts

- A statement that runs although the connection's settings should refuse it: a write on a read-only
  connection, rows of a blocked table, the value of a masked column, a second statement, a denied function.
- Host, port, user, password or tunnel output reaching the agent.
- The agent getting the setup page's link or approving its own proposal or change.
- A config edit made outside the setup page that widens access without your confirmation.
- Any way for another local user or a web page to use the setup page.

## What does not

The server does not protect against an agent that can read your files or run shell commands as you: it can
read the config and password files directly. [docs/security.md](docs/security.md) describes each layer and
where the protection ends. What the database account's own grants allow is also outside the server's
control: the grants are the real boundary.

## Supported versions

Fixes go into the latest release. Before 1.0 there are no maintenance branches.
