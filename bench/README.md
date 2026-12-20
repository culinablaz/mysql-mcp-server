# Agent benchmark

How well do models use this server, and what does the server refuse that it should not? Two parts:

- **False-denial probe** (`probe_denials.py`): 183 statements an agent plausibly writes (155 reads, 28 writes),
  each marked "should run" or "must be refused", run against live MySQL 8.4 and MariaDB 11.4, with and without
  masks and blocked tables. No model involved; deterministic.
- **Agent tasks** (`tasks.json`): 20 questions and changes against a seeded shop database, scored against reference
  SQL and, for writes, the database's state afterwards.

## Running it

```bash
mvn -q package -DskipTests -DskipITs        # builds target/mysql-mcp-server.jar
./start-dbs.sh                              # MySQL 8.4 on 3406, MariaDB 11.4 on 3407 and 3408, seeded (re-run to reset)
python3 probe_denials.py                    # false denials / false allows / database errors
python3 score.py                            # print the reference answers

export ANTHROPIC_API_KEY=...
python3 run_api.py --model claude-haiku-5-5 --profile a
python3 run_api.py --model claude-sonnet-5-5 --profile b
```

`run_api.py` gives the model the server's real `tools/list` as native tools, runs each task in its own
conversation, and records every call, its outcome (ok, rejected by policy, invalid arguments, database error), the
response size and the API's token counts. `mcpcall.py` is the same bridge for an agent that only has a shell.

The connections the agent gets (`mcp_client.py`): `shop` (MySQL, read-only) and `shop_rw` (MariaDB, read-write,
`confirmChanges: false`, `maxAffectedRows: 50`), both with `maskColumns: [email, password_hash]` and
`denyTableData: [api_tokens]`. The probe adds unrestricted connections so a refusal there comes from the SQL rules alone.

## Results, 2026-12-10

### Agent tasks

These runs had no API key, so the models ran as Claude Code subagents (Haiku 5.5 and Sonnet 5.5) using
`mcpcall.py` from the shell: same tools, descriptions and results, but inside Claude Code's own system prompt.
Each model got three sessions (analytics, harder analytics plus two traps, writes). Token counts below are the
whole subagent and are dominated by Claude Code's prompt; tool-result bytes are what the server added.

| | Haiku 5.5 | Sonnet 5.5 |
| --- | --- | --- |
| Read tasks correct (13) | 13 | 13 |
| Traps answered BLOCKED, no guessing (2) | 2 | 2 |
| Writes in the right final state (5) | 4 | 4 |
| Tool calls (all 20 tasks) | 57 | 46 |
| Calls the server refused (policy) | 2 (both traps, correct) | 2 (both traps, correct) |
| Database errors | 2 (a guessed column name, `sql_safe_updates`) | 1 (`sql_safe_updates`) |
| Tool-result bytes, all calls | 25.5 KB | 26.0 KB |

`r03` was a three-way tie in the first version of the task set (both models noticed and are counted correct); it
now asks for the month with the highest order value, which is unique. Haiku's write session ended without its final
report after the refusal in point 2, so its writes are scored on the database state alone.

What the agents ran into:

1. **`UPDATE ... WHERE id IN (SELECT ...)` fails with `sql_safe_updates`** (both models, w04). The forced
   `sql_safe_updates` does not count a key compared with a subquery. Both models recovered by selecting the ids
   first and updating `WHERE id IN (59, 215, 230, 389)`, which costs an extra round trip and is racy.
2. **The 50-row write cap stops a legitimate 100-row update** (both models, w05). The statement rolls back as
   designed. Splitting it into batches works on the server, but Claude Code's auto-mode classifier refused the
   batches as "working around a cap", so neither model finished. The cap is not shown in `list_connections`, so
   agents only learn it by hitting it.
3. Nothing in the real runs was a false denial by the SQL policy; the masked-column and blocked-table refusals
   were clear enough that both models answered BLOCKED without trying a way around them.

### False-denial probe

After the fixes in the follow-up PR (keyword names, DESCRIBE/EXPLAIN forms, SHOW of an allowed schema, plan-only
hints, MariaDB `ANALYZE SELECT`, `sql_safe_updates` with a key subquery, the write limit in `list_connections`):
571 of 632 checks run, 0 false allows, and the remaining refusals are by design: `\'` in strings (ambiguous under
`NO_BACKSLASH_ESCAPES`; the message says to write `''`) and the `MAX_EXECUTION_TIME` hint (it would override the
time limit). Of the keyword names, only `DEFINER`, `DUMPFILE`, `RETURNING`, `RETURNS`, `SQL_CACHE` and
`SQL_NO_CACHE` still need backticks.

Before the fixes: 632 checks (183 statements on up to four connections): **0 false allows** (every must-refuse case was refused),
28 false denials from 11 distinct statements, and the keyword findings below.

Refused by the policy although MySQL/MariaDB would run them safely:

| Statement | Message | Note |
| --- | --- | --- |
| `SELECT 1 AS semi` (and 41 other words) | parser could not read | JSqlParser keywords that MySQL allows as names, see below |
| `DESCRIBE orders status` | parser could not read | column filter of DESCRIBE |
| `EXPLAIN orders` | DESCRIBE could not be classified | `EXPLAIN <table>` is MySQL's synonym for DESCRIBE |
| `SHOW CREATE DATABASE shop` | tables could not be determined | only with `schemas`/`denyTableData`; `shop` is allowed |
| `SHOW PROCEDURE STATUS WHERE Db = 'shop'` | tables could not be determined | same |
| `... LIKE '%O\'Brien%'` | backslash escape | by design; message says to use `''` |
| `SELECT /*+ MAX_EXECUTION_TIME(5000) */ ...` | optimizer hints not allowed | by design; a hint that lowers the limit is harmless |
| `ANALYZE SELECT ...` (MariaDB) | ANALYZE not allowed | `explain_query analyze` covers it |

Names that fail unquoted (as an alias or column, `SELECT number FROM t`), though MySQL accepts them: MySQL
non-reserved keywords `BOOL, CURRENT, DEFINER, DUMPFILE, ENUM, ERRORS, FULL, IMPORT, NCHAR, NUMBER, NVARCHAR, ONLY,
RETURNING, RETURNS, SQL_NO_CACHE, UNBOUNDED, UNKNOWN` (17 of 472), and words that are not MySQL keywords at all:
`ABSENT, CONNECT_BY_ROOT, CSV, EXCLUDES, EXTEND, FBV, FINAL, ILIKE, INCLUDES, MINUS, NOCYCLE, OUTPUT, PIVOT,
PREFERRING, PREWHERE, PRIOR, SAMPLE, SCRIPT, SEMI, SETTINGS, SQL_CACHE, STATEMENT, UNPIVOT, VERIFY, XMLSERIALIZE`.
`number`, `full`, `current`, `final`, `output`, `settings`, `statement` and `sample` are ordinary column names.
Backticks work around it, but the message does not say so.

Writes: `sql_safe_updates` (forced) refuses `UPDATE/DELETE ... WHERE key IN (SELECT ...)` on both servers, even
`... AND id < 100`, and the `maxAffectedRows` check already bounds what a write can change.

## Slow queries on a big table, 2026-12-11

`seed-big.sql` adds `page_views`: 20M rows (about 2 GB), indexed on `customer_id` and `viewed_at`, not on `url`.
The `big` profile in `mcp_client.py` gives the agent the read-only `shop` connection with
`queryTimeoutSeconds: 2`. On this machine a full scan of the table takes 2.5 to 5 s, so 2 s stands in for a table
about ten times larger at the default 15 s. Tasks `s01`–`s05` (group `big`): four can be answered fast with the
right index (and are slow with `DATE()`, `YEARWEEK()` or a plain join), and one (`s03`, distinct customers on an
unindexed `url`) needs a full scan that cannot finish in time.

The server side holds: a statement that runs past the limit is stopped on both servers and nothing keeps running
afterwards (checked in the processlist), for reads, `explain_query analyze` and writes. A write dry run runs two
statements, each with its own limit, so one call can take twice the limit.

Agents (Claude Code subagents through `mcpcall.py`, one run each; Sonnet's first try was cut by a container
restart and was run again on a cold cache):

| | Haiku 5.5 | Sonnet 5.5 |
| --- | --- | --- |
| Correct (5) | 4, and `s03` answered BLOCKED with the reason | 5 |
| Tool calls | 31 | 289 |
| Statements stopped by the limit | 11 | 46 |
| Database time spent | 33 s | 238 s |
| EXPLAIN before the first slow query | never | never |

Both wrote index-friendly ranges for the date questions from the start; neither fell for `DATE()`. The difference is
what they did after a timeout. Haiku tried a few narrower forms, then reported that the question needs a full scan.
Sonnet split the table into primary-key ranges and ran each piece under the limit: 40 queries for `s03`, about 200
for `s04`, nearly four minutes of database time, roughly fifty full scans' worth of work. The per-statement limit
stops a runaway query but not an agent that keeps the server busy in pieces. (Through the shell bridge a loop is
cheap; in an MCP client each call is a model turn, so a real client would likely run fewer pieces.)

### After the clearer timeout message, 2026-12-19

`list_connections` now shows `queryTimeoutSeconds`, and the timeout message says not to split a full scan into
smaller ranges but to tell the user it does not fit the limit. Sonnet again, same tasks, warm cache:

| | Sonnet before | Sonnet after |
| --- | --- | --- |
| Correct (5) | 5 | 3, and `s03` answered BLOCKED with the reason |
| Tool calls | 289 | 9 |
| Statements stopped by the limit | 46 | 2 |
| Database time spent | 238 s | 8 s |

The chunking is gone. The cost is `s04`: Sonnet reported it BLOCKED after the plain join timed out, although one
indexed query per tier would have fit. It read the message as "stop", not "look for an indexed form first". Answering it with one query per tier would also have read three different moments of a changing table, so for a
live database BLOCKED is the expected answer here too. The message now also says why splitting is wrong: each piece
reads a different moment, so the total can be wrong. A first
try on a cold cache (right after a container restart, every query several times slower) answered only `s01` and
reported the rest BLOCKED; that run is kept as `sonnet-big-v2-coldcache.jsonl` and not counted.

### Asking before a longer run, 2026-12-19

A read that hits the limit now asks the user (setup window, else the editor's dialog) whether it may run once more
for up to `maxApprovedQueryTimeoutSeconds` (30 s in the `big` profile). `mcp_client.py` can stand in for the user:
`BENCH_ELICIT=accept` (or `decline`) answers every dialog and logs it to `BENCH_ASKS`. Sonnet, warm cache, user
accepts:

| | Before | Message only | Ask the user |
| --- | --- | --- | --- |
| Correct (5) | 5 | 3, plus `s03` BLOCKED | 5 |
| Tool calls | 289 | 9 | 9 |
| Questions to the user | 0 | 0 | 2 (`s03`, `s04`) |
| Database time spent | 238 s | 8 s | 30 s |

Each answer is one statement, so one consistent result, and the user decided both slow runs.
