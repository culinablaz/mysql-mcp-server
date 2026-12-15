#!/usr/bin/env python3
"""Command-line bridge to the MCP server, for agents that have a shell but no MCP client (in-session runs).

  mcpcall.py tools                         print tools/list as the model would see it (name, description, schema)
  mcpcall.py <task_id> <tool> '<json args>' call a tool and print its result; every call is logged
  mcpcall.py <task_id> <tool> -              same, reading the JSON arguments from stdin

Environment: BENCH_PROFILE (a|b) picks the config, BENCH_LOG the JSON-lines log file.
Each call starts the server (about a second): calls are independent, as every tool call is its own transaction.
"""
import json
import os
import sys
import time

import mcp_client


def main():
    profile = os.environ.get("BENCH_PROFILE", "a")
    log = os.environ.get("BENCH_LOG")
    args = sys.argv[1:]
    if not args:
        print(__doc__)
        return 2
    server = mcp_client.McpServer(profile)
    try:
        if len(args) == 2 and args[1] in ("tools", "tools/list"):
            args = ["tools"]  # "<task_id> tools" is a common slip; it means the same
        if args[0] == "tools":
            tools = server.tools()
            print(json.dumps([{k: t[k] for k in ("name", "description", "inputSchema") if k in t} for t in tools],
                             indent=1))
            if log:
                with open(log, "a") as f:
                    f.write(json.dumps({"t": time.time(), "task": "-", "tool": "tools/list"}) + "\n")
            return 0
        if len(args) < 2:
            print("usage: mcp <task_id> <tool> '<json args>'")
            return 2
        task, tool = args[0], args[1]
        raw = args[2] if len(args) > 2 else "{}"
        if raw == "-":
            raw = sys.stdin.read()
        try:
            arguments = json.loads(raw)
        except json.JSONDecodeError as e:
            print(f"arguments are not valid JSON: {e}")
            if log:
                with open(log, "a") as f:
                    f.write(json.dumps({"t": time.time(), "task": task, "tool": tool, "outcome": "bad_json",
                                        "raw": raw}) + "\n")
            return 1
        start = time.time()
        err, text = server.call_tool(tool, arguments)
        outcome = mcp_client.classify(err, text)
        print(text)
        if log:
            with open(log, "a") as f:
                f.write(json.dumps({"t": start, "ms": int((time.time() - start) * 1000), "task": task, "tool": tool,
                                    "args": arguments, "outcome": outcome, "bytes": len(text.encode()),
                                    "text": text[:600]}) + "\n")
        return 1 if err else 0
    finally:
        server.close()


if __name__ == "__main__":
    sys.exit(main())
