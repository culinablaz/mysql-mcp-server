#!/usr/bin/env python3
"""Scores an in-session run (mcpcall.py): the agent's final report against the reference answers, the database's
state for writes, and what its calls cost.

  score_session.py <profile> <refs.json> <answers.txt> <log.jsonl> [asks.jsonl]

refs.json is what `score.py <profile>` printed before the run; answers.txt holds the `TASK <id> FINAL: ...` lines.
"""
import collections
import json
import re
import sys

import score


def lines(path):
    return [json.loads(line) for line in open(path)]


def main():
    profile, refs_file, answers_file, log_file = sys.argv[1:5]
    refs = json.load(open(refs_file))
    answers = dict(re.findall(r"TASK\s+`?(\w+)`?\s+(FINAL:.*)", open(answers_file).read()))
    calls = [c for c in lines(log_file) if c["tool"] != "tools/list"]
    attempted = {c["task"] for c in calls} | set(answers)
    out = []
    for t in score.load_tasks(profile):
        if t["id"] not in attempted:
            continue
        final = score.final_answer(answers.get(t["id"]))
        ok, why = score.judge(t, refs[t["id"]], final)
        if ok and not score.check_write(t, score.write_target(profile)):
            ok, why = False, "database not in the expected state"
        mine = [c for c in calls if c["task"] == t["id"]]
        out.append(ok)
        print(f"{t['id']:26} {'PASS' if ok else 'FAIL'}  calls={len(mine):2}  {final}  {why}")
    outcomes = collections.Counter(c["outcome"] for c in calls)
    elapsed = 0
    for c in calls:
        m = re.search(r'"elapsedMs":(\d+)', c.get("text", ""))
        elapsed += int(m.group(1)) if m else 0
    print(json.dumps({"passed": sum(out), "tasks": len(out), "calls": len(calls), "outcomes": outcomes,
                      "tools": collections.Counter(c["tool"] for c in calls),
                      "resultBytes": sum(c.get("bytes", 0) for c in calls), "reportedDatabaseMs": elapsed,
                      "callMs": sum(c.get("ms", 0) for c in calls),
                      "asks": len(lines(sys.argv[5])) if len(sys.argv) > 5 else 0}))


if __name__ == "__main__":
    main()
