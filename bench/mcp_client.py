"""Minimal MCP stdio client for the benchmark (no dependencies).

Starts the server jar with a generated config and speaks JSON-RPC over its stdin/stdout.
"""
import json
import os
import pathlib
import subprocess
import threading
import time

BENCH = pathlib.Path(__file__).resolve().parent
JAR = BENCH.parent / "target" / "mysql-mcp-server.jar"

CONFIG = """\
defaults:
  maxRows: 200
  maxAffectedRows: 50
setup:
  agentProposals: true
connections:
  shop:
    description: Shop database (MySQL 8.4), read only
    host: 127.0.0.1
    port: 3406
    database: shop
    user: root
    password: "${{env:BENCH_DB_PASSWORD}}"
    access: read-only
    allowPublicKeyRetrieval: true
    schemas: [shop]
    denyTableData: [api_tokens]
    maskColumns: [email, password_hash]
  shop_rw:
    description: Writable copy of the shop database (MariaDB 11.4)
    host: 127.0.0.1
    port: {rw_port}
    database: shop
    user: root
    password: "${{env:BENCH_DB_PASSWORD}}"
    access: read-write
    confirmChanges: false
    schemas: [shop]
    denyTableData: [api_tokens]
    maskColumns: [email, password_hash]
"""


# Extra connections for the false-denial probe only: the same databases with no masks or blocked tables,
# so a refusal there comes from the SQL rules alone. Agents never get this profile.
PROBE_EXTRA = """\
  open_mysql:
    host: 127.0.0.1
    port: 3406
    database: shop
    user: root
    password: "${env:BENCH_DB_PASSWORD}"
    access: read-only
    allowPublicKeyRetrieval: true
  open_maria:
    host: 127.0.0.1
    port: 3407
    database: shop
    user: root
    password: "${env:BENCH_DB_PASSWORD}"
    access: read-only
  rw_mysql:
    host: 127.0.0.1
    port: 3406
    database: shop
    user: root
    password: "${env:BENCH_DB_PASSWORD}"
    access: read-write
    confirmChanges: false
    allowPublicKeyRetrieval: true
    schemas: [shop]
    denyTableData: [api_tokens]
    maskColumns: [email, password_hash]
"""


# The slow-query benchmark: the read-only shop connection with a 2-second limit, standing in for a table ten
# times larger at the default 15 seconds. Writes are not part of it.
BIG = """\
defaults:
  maxRows: 200
  queryTimeoutSeconds: 2
  maxApprovedQueryTimeoutSeconds: 30
setup:
  agentProposals: true
connections:
  shop:
    description: Shop database (MySQL 8.4), read only
    host: 127.0.0.1
    port: 3406
    database: shop
    user: root
    password: "${env:BENCH_DB_PASSWORD}"
    access: read-only
    allowPublicKeyRetrieval: true
    schemas: [shop]
    denyTableData: [api_tokens]
    maskColumns: [email, password_hash]
"""


# PostgreSQL (start-postgres.sh): one server, a database per run. {options} are the lines that differ.
PG_CONNECTION = """\
  {name}:
    type: postgres
    description: {description}
    host: 127.0.0.1
    port: 3409
    database: {database}
    user: shop
    password: "${{env:BENCH_DB_PASSWORD}}"
    schemas: [public]
"""
PG_GUARDS = """\
    denyTableData: [api_tokens]
    maskColumns: [email, password_hash]
"""


def pg_connection(name, description, database, *options, guards=True):
    text = PG_CONNECTION.format(name=name, description=description, database=database)
    return text + "".join(f"    {o}\n" for o in options) + (PG_GUARDS if guards else "")


def pg_config(profile: str) -> str:
    """'pg-big': the slow-query benchmark. 'pg-NAME': shop reads shop_seed, shop_rw writes to the copy shop_NAME.
    'pg-NAME-refusals' adds shop_live, where every change asks the user. 'pg-probe' is for probe_postgres.py."""
    head = "defaults:\n  maxRows: 200\n"
    setup = "setup:\n  agentProposals: true\n  approveIn: editor\nconnections:\n"
    shop = ("shop", "Shop database (PostgreSQL 18), read only")
    if profile == "pg-big":
        # On PostgreSQL the full scan takes 1.5 s where MySQL's took 2.5 to 5 s, so the limit is 1 s, not 2.
        return (head + "  queryTimeoutSeconds: 1\n  maxApprovedQueryTimeoutSeconds: 30\n" + setup
                + pg_connection(*shop, "shop_big", "access: read-only"))
    copy = "shop_" + profile.split("-")[1]
    text = (head + "  maxAffectedRows: 50\n" + setup + pg_connection(*shop, "shop_seed", "access: read-only")
            + pg_connection("shop_rw", "Writable copy of the shop database (PostgreSQL 18)", copy,
                            "access: read-write", "confirmChanges: false"))
    if profile.endswith("-refusals"):
        text += pg_connection("shop_live", "Live shop database (PostgreSQL 18), the user approves every change",
                              copy + "_live", "access: ddl", "confirmChanges: true")
    if profile == "pg-probe":
        text += pg_connection("open", "No masks or blocked tables", "shop_seed", "access: read-only", guards=False)
    return text


def config_path(profile: str) -> pathlib.Path:
    """Writes and returns the config for a profile: 'a' writes to MariaDB on 3407, 'b' on 3408, 'probe' adds
    unrestricted read-only connections, 'pg-...' is PostgreSQL (see pg_config)."""
    d = BENCH / "run" / f"config-{profile}"
    d.mkdir(parents=True, exist_ok=True)
    p = d / "config.yaml"
    if profile.startswith("pg-"):
        text = pg_config(profile)
    else:
        text = BIG if profile.startswith("big") else CONFIG.format(rw_port=3408 if profile == "b" else 3407)
    if profile == "probe":
        text += PROBE_EXTRA
    if not p.exists() or p.read_text() != text:
        p.write_text(text)
        p.chmod(0o600)
    return p


class McpServer:
    def __init__(self, profile: str = "a"):
        env = dict(os.environ)
        env.setdefault("BENCH_DB_PASSWORD", "bench-root-pw")
        env["XDG_STATE_HOME"] = str(BENCH / "run" / "state")
        self.proc = subprocess.Popen(
            ["java", "-jar", str(JAR), "--config", str(config_path(profile))],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=open(BENCH / "run" / f"server-{profile}.log", "ab"),
            env=env, text=True, bufsize=1)
        self._id = 0
        self._lock = threading.Lock()
        # BENCH_ELICIT=accept|decline stands in for a user who answers every question the server asks in the
        # editor's dialog (MCP elicitation); each question is logged to BENCH_ASKS. Unset: no dialogs, as before.
        self.elicit = os.environ.get("BENCH_ELICIT")
        caps = {"elicitation": {"form": {}}} if self.elicit else {}
        self.call("initialize", {"protocolVersion": "2025-11-25", "capabilities": caps,
                                 "clientInfo": {"name": "agent-bench", "version": "1"}})
        self.notify("notifications/initialized")

    def notify(self, method, params=None):
        msg = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            msg["params"] = params
        self.proc.stdin.write(json.dumps(msg) + "\n")
        self.proc.stdin.flush()

    def call(self, method, params=None, timeout=120):
        with self._lock:
            self._id += 1
            rid = self._id
            msg = {"jsonrpc": "2.0", "id": rid, "method": method}
            if params is not None:
                msg["params"] = params
            self.proc.stdin.write(json.dumps(msg) + "\n")
            self.proc.stdin.flush()
            deadline = time.time() + timeout
            while time.time() < deadline:
                line = self.proc.stdout.readline()
                if not line:
                    raise RuntimeError("server exited")
                resp = json.loads(line)
                if resp.get("method") == "elicitation/create" and "id" in resp:
                    self._answer(resp)
                    continue
                if resp.get("id") == rid and "method" not in resp:
                    if "error" in resp:
                        raise RuntimeError(resp["error"])
                    return resp["result"]
                # notifications / server requests are ignored (no elicitation in the benchmark)
            raise TimeoutError(method)

    def _answer(self, req):
        asks = os.environ.get("BENCH_ASKS")
        if asks:
            with open(asks, "a") as f:
                f.write(json.dumps({"t": time.time(), "answer": self.elicit,
                                    "message": req.get("params", {}).get("message", "")}) + "\n")
        time.sleep(1.2)  # the server ignores an answer that comes sooner than a person could read the question
        result = {"action": self.elicit} if self.elicit == "decline" else {"action": "accept", "content": {}}
        self.proc.stdin.write(json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": result}) + "\n")
        self.proc.stdin.flush()

    def tools(self):
        return self.call("tools/list")["tools"]

    def call_tool(self, name, arguments):
        """Returns (is_error, text)."""
        r = self.call("tools/call", {"name": name, "arguments": arguments})
        text = "\n".join(c.get("text", "") for c in r.get("content", []))
        return bool(r.get("isError")), text

    def close(self):
        try:
            self.proc.stdin.close()
            self.proc.wait(10)
        except Exception:
            self.proc.kill()


def classify(is_error: bool, text: str) -> str:
    """ok | rejected (the server's policy said no) | invalid (bad arguments) | db_error | error"""
    if not is_error:
        return "ok"
    if text.startswith("Rejected:"):
        return "rejected"
    if text.startswith("Invalid arguments:") or "input validation failed" in text:
        return "invalid"
    return "db_error"
