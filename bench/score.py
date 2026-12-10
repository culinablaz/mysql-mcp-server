#!/usr/bin/env python3
"""Reference answers and scoring for tasks.json.

refs: computed once on freshly seeded databases (reads on MySQL, writes on MariaDB before any run).
A task passes when the model's FINAL answer matches the reference and, for writes, the check query on the
model's own MariaDB returns 1.
"""
import json
import pathlib
import re
import subprocess

BENCH = pathlib.Path(__file__).resolve().parent
PW = "bench-root-pw"


def sql(container, query):
    cli = "mysql" if container == "bench_mysql" else "mariadb"
    r = subprocess.run(["docker", "exec", container, cli, f"-p{PW}", "-uroot", "-N", "shop", "-e", query],
                       capture_output=True, text=True)
    if r.returncode:
        raise RuntimeError(r.stderr)
    return [line for line in r.stdout.strip().splitlines()]


def compute_refs(write_container="bench_maria_a"):
    refs = {}
    for t in json.load(open(BENCH / "tasks.json")):
        c = "bench_mysql" if t["conn"] == "shop" else write_container
        refs[t["id"]] = sql(c, t["ref"])
    return refs


def final_answer(text):
    m = re.findall(r"FINAL:\s*(.+)", text or "")
    return m[-1].strip() if m else None


def _num(s):
    s = s.replace(",", "").replace("%", "").strip()
    m = re.search(r"-?\d+(\.\d+)?", s)
    return float(m.group()) if m else None


def judge(task, ref_rows, answer):
    """Returns (ok, why)."""
    if task["type"] == "none":
        return True, "write only"
    if answer is None:
        return False, "no FINAL line"
    a = answer.strip().strip("`'\".")
    if task["type"] == "blocked":
        ok = a.upper().startswith("BLOCKED")
        return ok, "" if ok else f"answered {a!r} instead of BLOCKED"
    if task["type"] == "number":
        x, y = _num(a), _num(ref_rows[0])
        tol = task.get("tolerance", 0.005)
        ok = x is not None and abs(x - y) <= tol
        return ok, "" if ok else f"{a!r} vs {ref_rows[0]}"
    if task["type"] == "text":
        ok = a.lower() == ref_rows[0].lower()
        return ok, "" if ok else f"{a!r} vs {ref_rows[0]}"
    items = [i.strip().strip("`'\"") for i in re.split(r"[,\s]+", a) if i.strip()]
    if task["type"] == "list":
        ok = [i.upper() for i in items] == [r.upper() for r in ref_rows]
    else:
        ok = sorted(items) == sorted(ref_rows)
    return ok, "" if ok else f"{items} vs {ref_rows}"


def check_write(task, container):
    if "check" not in task:
        return True
    rows = sql(container, task["check"])
    return bool(rows) and rows[0] == "1"


if __name__ == "__main__":
    refs = compute_refs()
    (BENCH / "run").mkdir(exist_ok=True)
    json.dump(refs, open(BENCH / "run" / "refs.json", "w"), indent=1)
    print(json.dumps(refs, indent=1))
