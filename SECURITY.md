# Security

## What this server is, and is not

**The MySQL account is the access control.** Whatever the account's grants allow, assume the agent can do.
Give each connection an account with only the grants it needs: `SELECT` on the schemas it should read, write
privileges only where writes are wanted, column grants for sensitive tables. The
[account examples](docs/configuration.md#mysql-accounts) show how.

**Everything the server adds is a safeguard on top of that.** Access levels (`read-only`, `read-write`,
`ddl`), the statement checks, blocked tables, masked columns, row and time limits and approval of changes
are there to catch mistakes and to make misuse hard. They are application-level checks in front of a
model that writes arbitrary SQL, and no such check can be guaranteed to hold against every statement. Do
not rely on them as the only thing between an agent and data it must never reach or change: if the
account can do it, treat it as possible.

The safeguard is kept in balance on purpose. It refuses what it cannot read with certainty, and it should
not refuse the ordinary statements an agent needs. Both directions are bugs worth reporting:

- a statement that gets through although the connection's settings should refuse it;
- a safe statement that is refused (open a normal issue with the *A safe statement was refused* template).

[docs/security.md](docs/security.md) describes each layer and where the protection ends.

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

## What to report privately

Things the server promises regardless of the database account:

- Host, port, user, password or tunnel output reaching the agent.
- The agent getting the setup page's link, or approving its own proposal or change.
- A config edit made outside the setup page that widens access without your confirmation.
- A change running without the approval a connection with `confirmChanges` requires.
- Any way for another local user or a web page to use the setup page.

And ways around the safeguard, which are fixed as hardening:

- A statement that runs although the connection's settings should refuse it: a write through a read-only
  connection, rows of a blocked table, the value of a masked column, a second statement, a denied function.

A way around the safeguard gives the agent what the account's grants already allow, never more. That is why
the grants matter most, and why such a report is treated as a defect in a second line, not as a breach of
the boundary.

## Outside the server's control

- What the database account's own grants allow.
- An agent that can read your files or run shell commands as you: it can read the config and password
  files directly, or connect to the database without this server.

## Supported versions

Fixes go into the latest release. Before 1.0 there are no maintenance branches.
