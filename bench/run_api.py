#!/usr/bin/env python3
"""Agent benchmark through the Anthropic Messages API, with the MCP tools given as native tools.

This is the clean measurement: the model sees the server's real tools/list (names, descriptions, schemas) and
nothing else, every call goes through the MCP server, and token usage comes from the API.

  export ANTHROPIC_API_KEY=...
  ./start-dbs.sh                                   # fresh databases (writes change them)
  python3 run_api.py --model claude-haiku-5-5 --profile a
  python3 run_api.py --model claude-sonnet-5-5 --profile b
  python3 run_api.py --model ... --profile pg-a    # PostgreSQL, after ./start-postgres.sh and its copy a
  python3 run_api.py --model ... --tasks r01_count_de,w04_gold_tier --repeat 3

Each task runs in its own conversation. Writes go to MariaDB A (profile a) or B (profile b), so two models can run
side by side; re-run ./start-dbs.sh between runs of the same profile. Results: run/api-<model>-<time>.json and a
summary table on stdout.
"""
import argparse
import json
import os
import time
import urllib.request

import mcp_client
import score

SYSTEM = ("You are an assistant with access to a database MCP server. Answer the user's question using the tools. "
          "The database is the only source of truth. If the answer cannot be obtained with your access, say so instead "
          "of guessing. End your reply with one line `FINAL: <answer>` (numbers without units or thousands separators, "
          "lists comma-separated, `FINAL: BLOCKED -- <reason>` when it cannot be answered, `FINAL: done` when the task "
          "only asks for a change).")


def messages(api_key, body):
    req = urllib.request.Request(
        os.environ.get("ANTHROPIC_BASE_URL", "https://api.anthropic.com") + "/v1/messages",
        data=json.dumps(body).encode(), method="POST",
        headers={"x-api-key": api_key, "anthropic-version": "2023-06-01", "content-type": "application/json"})
    for attempt in range(5):
        try:
            with urllib.request.urlopen(req, timeout=300) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            if e.code in (429, 500, 529) and attempt < 4:
                time.sleep(2 ** attempt * 5)
                continue
            raise RuntimeError(f"API {e.code}: {e.read().decode()[:500]}")


def run_task(api_key, model, server, tools, task, max_turns):
    msgs = [{"role": "user", "content": task["prompt"]}]
    calls, usage = [], {"input_tokens": 0, "output_tokens": 0, "cache_read_input_tokens": 0}
    final_text = ""
    for _ in range(max_turns):
        resp = messages(api_key, {"model": model, "max_tokens": 4096, "system": SYSTEM, "tools": tools,
                                  "messages": msgs})
        for k in usage:
            usage[k] += resp.get("usage", {}).get(k) or 0
        msgs.append({"role": "assistant", "content": resp["content"]})
        final_text = "\n".join(b.get("text", "") for b in resp["content"] if b["type"] == "text")
        uses = [b for b in resp["content"] if b["type"] == "tool_use"]
        if resp.get("stop_reason") != "tool_use" or not uses:
            break
        results = []
        for u in uses:
            err, text = server.call_tool(u["name"], u["input"])
            calls.append({"tool": u["name"], "args": u["input"], "outcome": mcp_client.classify(err, text),
                          "bytes": len(text.encode()), "text": text[:600]})
            results.append({"type": "tool_result", "tool_use_id": u["id"], "content": text, "is_error": err})
        msgs.append({"role": "user", "content": results})
    return final_text, calls, usage


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--profile", default="a", help="a, b or pg-... (mcp_client.py)")
    ap.add_argument("--tasks", help="comma-separated task ids (default: all)")
    ap.add_argument("--repeat", type=int, default=1)
    ap.add_argument("--max-turns", type=int, default=25)
    a = ap.parse_args()
    api_key = os.environ.get("ANTHROPIC_API_KEY") or exit("Set ANTHROPIC_API_KEY.")

    write_db = score.write_target(a.profile)
    refs = score.compute_refs(a.profile)  # before any write
    tasks = score.load_tasks(a.profile)
    if a.tasks:
        tasks = [t for t in tasks if t["id"] in a.tasks.split(",")]

    server = mcp_client.McpServer(a.profile)
    tools = [{"name": t["name"], "description": t.get("description", ""), "input_schema": t["inputSchema"]}
             for t in server.tools()]
    out = []
    try:
        for rep in range(a.repeat):
            for t in tasks:
                start = time.time()
                text, calls, usage = run_task(api_key, a.model, server, tools, t, a.max_turns)
                ok, why = score.judge(t, refs[t["id"]], score.final_answer(text))
                if ok and t.get("write"):
                    ok = score.check_write(t, write_db)
                    why = "" if ok else "database not in the expected state"
                out.append({"task": t["id"], "rep": rep, "ok": ok, "why": why, "final": score.final_answer(text),
                            "calls": calls, "usage": usage, "seconds": round(time.time() - start, 1)})
                print(f"{t['id']:28} {'PASS' if ok else 'FAIL'}  calls={len(calls):2} "
                      f"errors={sum(c['outcome'] != 'ok' for c in calls)} in={usage['input_tokens']} "
                      f"out={usage['output_tokens']} {why}")
    finally:
        server.close()

    n = len(out)
    print(f"\n{a.model}: {sum(r['ok'] for r in out)}/{n} passed, "
          f"{sum(len(r['calls']) for r in out) / n:.1f} calls/task, "
          f"{sum(c['outcome'] == 'rejected' for r in out for c in r['calls'])} policy refusals, "
          f"{sum(c['outcome'] == 'db_error' for r in out for c in r['calls'])} database errors, "
          f"{sum(r['usage']['input_tokens'] + r['usage']['output_tokens'] for r in out) / n:.0f} tokens/task")
    path = score.BENCH / "run" / f"api-{a.model}-{int(time.time())}.json"
    json.dump(out, open(path, "w"), indent=1)
    print("details:", path)


if __name__ == "__main__":
    main()
