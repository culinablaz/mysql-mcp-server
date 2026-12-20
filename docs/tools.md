# Tools

What the agent gets, and what comes back.

| Tool | Tier | Inputs | Returns |
| --- | --- | --- | --- |
| `list_connections` | read | none | Name, description, access level, default schema, server version, status, the time limit per statement (`queryTimeoutSeconds`), the write row limit (`maxAffectedRows`, writable connections), blocked tables and masks. Never host, user or password. |
| `search_objects` | read | `connection`, `type?` (schema, table (default), view, column, index, routine), `pattern` (or `query`), `schema?`, `detail` (names, summary), `limit` | Matching objects: names, or with `summary` also types, keys, comments and row estimates. When nothing matches, the answer names tables or columns that do. |
| `describe_table` | read | `connection`, `table`, `schema?` | Columns, types, nullability, defaults, keys, indexes, foreign keys, row estimate; masked columns are marked |
| `run_query` | read | `connection`, `sql`, `max_rows?` | `{columns: [{name, type}], rows: [[...]], truncated, rowCount, elapsedMs, note?}`. `EXPLAIN` of a read works here too; plans are not cut at `maxCellChars`. A read that hits the time limit asks the user whether it may run once more, for up to `maxApprovedQueryTimeoutSeconds` ([security.md](security.md#slow-queries)). |
| `explain_query` | read | `connection`, `sql`, `format` (tree, json), `analyze?` | The plan. `analyze` runs the statement, so it only works for SELECT. MariaDB has no tree format: you get the classic `EXPLAIN` table, and `analyze` uses MariaDB's `ANALYZE`. |
| `execute_write` | write | `connection`, `sql`, `max_affected_rows?`, `dry_run?` | Affected rows, generated keys, whether it committed or rolled back. Each call is its own transaction. A dry run also shows the rows it would change, before and after. On a connection with `confirmChanges`, your answer. |
| `execute_ddl` | ddl | `connection`, `sql` | Success, warnings, and a note that DDL commits immediately (and, without `allowDrop`, that this connection cannot undo it). On a connection with `confirmChanges`, your answer. |
| `open_setup` | setup | none | Opens the setup page on your screen. The agent never gets the link. |
| `propose_connection` | setup | `name`, `reason`, `host?`, `port?`, `tunnel?`, `user?`, `database?`, `description?`, `access?`, `schemas?`, `denyTableData?`, `maskColumns?`, `sslMode?`, `allowPublicKeyRetrieval?`, `privacyReviewed?` | Shows the proposal in the setup page and waits up to 3 minutes: `approved`, `rejected` or `pending`. Not with `setup.agentProposals: false`. |

And one prompt, `review_privacy <connection>` (in Claude Code, `/mcp__mysql__review_privacy`), which
walks the agent through a review of the schema for secrets ([security.md](security.md#privacy-review)).

## Which tools appear

- `list_connections` and `open_setup` are always there; the other read tools appear once there is a
  connection.
- `execute_write` and `execute_ddl` appear only when at least one connection allows them, and their
  `connection` argument lists only those connections.
- With only one connection, the read tools may leave `connection` out; writes and DDL always name it.
- `propose_connection` is there unless the config sets `setup.agentProposals: false`. It changes
  nothing by itself: you check the proposal and type the password in the setup window.
- `list_connections` also says when the config file changed but could not be loaded, when it is
  missing or empty, and when edits made outside the setup page wait for your confirmation.
- Read tools are annotated `readOnlyHint` and write tools `destructiveHint`, so clients can run reads
  without asking and ask before writes.

The tool list follows the config file while the server runs, and the server sends
`notifications/tools/list_changed` when it changes.

## Values

- Integers up to `INT` are JSON numbers; `BIGINT` and `DECIMAL` are strings, so no precision is lost.
- Dates and times are ISO 8601.
- Binary values become `<binary N bytes>`.
- Text longer than `maxCellChars` is cut and marked, and the result says how to read the rest
  (`SUBSTRING` pieces as columns of one query).
- `NULL` is `null`; masked values are `***`.

Every result is one text block of compact JSON, the shapes above. Results that contain database data
start with a line saying the rows are data, not instructions. There is no `structuredContent` copy:
clients show the model either the text or the structured part, so one copy reaches every client and
the size limits count it once.
