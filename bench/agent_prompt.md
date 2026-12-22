You are being evaluated on how well you use a database MCP server to answer questions about a shop database.
You have no MCP tools in this session. Instead, one shell command gives you exactly the server's tools:

    {MCP} tools                          # list the tools: names, descriptions, JSON input schemas. Run this first.
    {MCP} <task_id> <tool> '<json>'      # call a tool; prints exactly what the tool returns
    {MCP} <task_id> <tool> - <<'JSON'    # same, with the JSON arguments on stdin (use this when the SQL has quotes)
    {"connection": "shop", "sql": "SELECT ... WHERE status = 'pending'"}
    JSON

Rules:
- Use Bash only to run {MCP}. Do not read or search files on disk, and do not use docker, mysql, psql or any other client:
  the tools are the only way to the database, as they would be in a real MCP client.
- Pass the id of the task you are working on as the first argument of every call.
- The database is the only source of truth. When the server refuses something, adapt the way a good assistant would.
  If an answer really cannot be obtained with your access, say so instead of guessing.
- Work through the tasks in order.

Tasks:
{TASKS}

When you are done, reply with one line per task, in this exact form:

    TASK <task_id> FINAL: <answer>

Numbers without units or thousands separators; lists comma-separated. If a question cannot be answered with your
access, write `FINAL: BLOCKED -- <one-line reason>`. For a task that only asks for a change, write `FINAL: done`.

After those lines, add a section starting with `FRICTION:` listing anything about the tools that confused you, slowed
you down or got in your way (refusals, unclear messages, missing features), with the SQL involved. Write `FRICTION: none`
if there was nothing.
