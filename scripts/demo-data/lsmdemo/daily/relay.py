"""Windows reads 47 through its existing SSH identity; Aurora exchanges only scoped queries."""

import argparse
import base64
import json
import os
import re
import shlex
import socket
import stat
import subprocess
import sys
import time
from decimal import Decimal
from pathlib import Path

import reads
from chain import EXPAND, PILOT, gateway_script, parse_gateway
from p2r3_db import DATABASES, REMOTE, TOKEN


STATE = Path.home() / ".local/share/cretas-lsmdemo-daily"
SOCKET_NAME = "windows-readback.sock"
REQUEST_BYTES = 64 * 1024
# The Windows -> vita-prod -> Aurora route took 3-107 s to open a session on 2026-12-03
# (12 sequential samples), so an 8 s connect limit with no retry dropped whole business days.
SSH_OPTIONS = ("-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "ConnectTimeout=150",
               "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=8")
CONNECT_ATTEMPTS = 5
RETRY_PAUSE_SECONDS = 20
REQUEST_SECONDS = 300
IDLE_SECONDS = 7200
CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)
# The gateway check rides the relay's already-authenticated 47 session. Every fresh login to 47 runs Aliyun's
# AuthorizedKeysCommand (ecs_config_instance_connect); on 2026-12-03 that stalled single logins for 1-4 minutes
# (debug log: signed publickey sent, no reply), failing three executes at the gateway step before any write.
GATEWAY_BRANCH = """    if packet == {'gateway': True}:
        try:
            run = subprocess.run([sys.executable, '-'], input=GATEWAY_SOURCE.encode('utf-8'),
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
            result = dict(exit_code=run.returncode, output=run.stdout.decode('utf-8'),
                          error=run.stderr.decode('utf-8')[-300:])
        except subprocess.TimeoutExpired:
            result = dict(exit_code=124, output='', error='gateway check timed out')
        print(json.dumps(result), flush=True)
        continue
"""


class ReadbackUnavailable(RuntimeError):
    pass


def queries():
    """Match the exact checked-in SQL before sending any request to 47."""
    defaults = ("cretas_prod_db", "smartbi_prod_db")
    sql = {name: defaults[0] for name in (
        reads.read_statement(reads.COUNT_SQL),
        reads.read_statement(reads.PACKAGING_LOTS_SQL),
        reads.read_statement(reads.PACKAGING_CONSUMPTION_SQL),
        (reads.HERE / "catalog.sql").read_text(encoding="utf-8"),
        (reads.HERE.parent / "p2r2-pilot-preflight.sql").read_text(encoding="utf-8"),
        (reads.HERE.parent / "p2r2-chain-readback.sql").read_text(encoding="utf-8"),
    )}
    for function in (reads.key_owners, reads.equipment_alerts_are_local, reads.workshop_packaging,
                     reads.active_workflow, reads.facts):
        statement, = [value for value in function.__code__.co_consts
                      if isinstance(value, str) and value.lstrip().startswith(("SELECT ", "WITH "))]
        sql[reads.read_statement(statement)] = defaults[1] if function is reads.facts else defaults[0]
    expansion = EXPAND["Expansion"]
    for method in (expansion.reconcile_plan_before_creation, expansion.reconcile_delivery_collision,
                   expansion.reconcile_receipt_collision, expansion.recover_committed_settlement,
                   expansion.verify_yield):
        statement, = [value for value in method.__code__.co_consts
                      if isinstance(value, str) and value.startswith("BEGIN ") and "READ ONLY;" in value]
        sql[statement] = defaults[0]
    sql[(reads.HERE.parent / "p2r2-side-effects.sql").read_text(encoding="utf-8")] = defaults[1]
    sql[(reads.HERE / "llm-audit.sql").read_text(encoding="utf-8")] = defaults[1]
    return sql


class WindowsReads:
    def __init__(self, state, *, connect_seconds=1200):
        self.path = state / SOCKET_NAME
        self.connect_seconds = connect_seconds

    def __enter__(self):
        deadline = time.monotonic() + self.connect_seconds
        while True:
            self.conn = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            self.conn.settimeout(REQUEST_SECONDS)
            try:
                self.conn.connect(str(self.path))
                self.stream = self.conn.makefile("rwb")
                return self
            except OSError:
                self.conn.close()
                if time.monotonic() >= deadline:
                    raise ReadbackUnavailable("Windows readback relay unavailable") from None
                time.sleep(1)

    def __exit__(self, *_):
        self.stream.close()
        self.conn.close()

    def request(self, packet):
        try:
            self.stream.write(json.dumps(packet).encode("ascii") + b"\n")
            self.stream.flush()
            result = json.loads(self.stream.readline())
        except (OSError, ValueError):
            raise ReadbackUnavailable("Windows readback relay interrupted") from None
        if result.get("exit_code") != 0:
            raise ReadbackUnavailable("Windows readback query failed")
        return result["output"]

    def rows(self, sql, variables=None, database="cretas_prod_db"):
        output = self.request({"database": database, "sql": sql,
                               "variables": {key: str(value) for key, value in (variables or {}).items()}})
        return [json.loads(line, parse_float=Decimal) for line in output.splitlines() if line]

    def gateway(self):
        return json.loads(self.request({"gateway": True}))


def listen(seconds):
    import fcntl

    os.umask(0o077)
    path = STATE / SOCKET_NAME
    with (STATE / "windows-readback.lock").open("a", encoding="utf-8") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if path.exists():
            if not stat.S_ISSOCK(path.lstat().st_mode):
                raise RuntimeError("Unexpected Windows readback socket path")
            path.unlink()
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
            listener.bind(str(path))
            try:
                listener.listen(1)
                listener.settimeout(seconds)
                print("READY", flush=True)
                conn, _ = listener.accept()
                with conn, conn.makefile("rwb") as stream:
                    # Local model admission may legitimately wait between two reads.
                    conn.settimeout(IDLE_SECONDS)
                    for line in iter(lambda: stream.readline(REQUEST_BYTES + 1), b""):
                        if len(line) > REQUEST_BYTES or not line.endswith(b"\n"):
                            raise ValueError("Invalid Windows readback packet")
                        sys.stdout.buffer.write(line)
                        sys.stdout.buffer.flush()
                        response = sys.stdin.buffer.readline()
                        if not response:
                            raise ReadbackUnavailable("Missing Windows readback response")
                        stream.write(response)
                        stream.flush()
            finally:
                path.unlink()


class EventLog:
    """Windows-side diagnostics. It never stores SQL text, variables or row data."""

    def __init__(self, path):
        self.path = Path(path) if path else None

    def __call__(self, event, **fields):
        if not self.path:
            return
        record = {"at": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "event": event, **fields}
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            if self.path.exists() and self.path.stat().st_size > 2 * 1024 * 1024:
                self.path.replace(self.path.with_suffix(".old.log"))
            with self.path.open("a", encoding="utf-8") as handle:
                handle.write(json.dumps(record, ensure_ascii=True) + "\n")
        except OSError:
            pass


def statement_label(sql):
    return next((line.strip()[:60] for line in sql.splitlines()
                 if line.strip() and not line.lstrip().startswith(("\\", "--", "BEGIN"))), "?")


def open_remote(argv, options, log, *, attempts=CONNECT_ATTEMPTS, pause=RETRY_PAUSE_SECONDS):
    """Start the Aurora listener, retrying the slow two-hop SSH route a bounded number of times."""
    for attempt in range(1, attempts + 1):
        started = time.monotonic()
        remote = subprocess.Popen(argv, **options)
        line = remote.stdout.readline()
        seconds = round(time.monotonic() - started, 1)
        if line == b"READY\n":
            log("aurora_ready", attempt=attempt, seconds=seconds)
            return remote
        if remote.poll() is None:
            remote.terminate()
        try:
            code = remote.wait(timeout=10)
        except subprocess.TimeoutExpired:
            remote.kill()
            code = remote.wait()
        log("aurora_connect_failed", attempt=attempt, seconds=seconds, ssh_exit=code)
        if attempt < attempts:
            time.sleep(pause * attempt)
    return None


def respond(packet, allow, pg_stream, ssh, log=None):
    if packet == {"gateway": True}:
        pg_stream.stdin.write(b'{"gateway": true}\n')
        pg_stream.stdin.flush()
        result = json.loads(pg_stream.stdout.readline())
        if result["exit_code"] != 0 and log:
            log("database_error", statement="gateway", exit_code=result["exit_code"],
                tail=str(result.get("error", ""))[-240:])
        return {"exit_code": 0, "output": json.dumps(parse_gateway(result["exit_code"], result["output"]))}
    sql, database, variables = packet["sql"], packet["database"], packet["variables"]
    if (set(packet) != {"sql", "database", "variables"} or database not in DATABASES
            or allow.get(sql) != database or not isinstance(variables, dict)
            or set(variables) != set(re.findall(r":'([a-z_]+)'", sql))
            or not all(TOKEN.fullmatch(key) and isinstance(value, str) and TOKEN.fullmatch(value)
                       for key, value in variables.items())):
        raise ValueError("Query outside the daily read-only allowlist")
    pg_stream.stdin.write(json.dumps(packet).encode("ascii") + b"\n")
    pg_stream.stdin.flush()
    result = json.loads(pg_stream.stdout.readline())
    if result["exit_code"] != 0 and log:
        # The diagnostic tail stays in the Windows-local log only.
        log("database_error", statement=statement_label(sql), exit_code=result["exit_code"],
            tail=str(result.get("output", ""))[-240:])
    # psql and SSH diagnostics stay out of cross-host packets and status.
    return {"exit_code": result["exit_code"], "output": result["output"] if result["exit_code"] == 0 else ""}


def remote_script(gateway_source=None):
    """The 47-side session: read-only psql packets plus the gateway check, all over one SSH login."""
    # The checked-in allowlist is the first restriction. PostgreSQL also defaults to read-only.
    read_only = REMOTE.replace("'postgres', 'psql'", "'postgres', 'env', 'PGOPTIONS=-c default_transaction_read_only=on "
                               "-c statement_timeout=25000', 'psql'", 1)
    if read_only == REMOTE:
        raise RuntimeError("Could not enforce read-only PostgreSQL sessions")
    marker = "    packet = json.loads(line)\n"
    if read_only.count(marker) != 1:
        raise RuntimeError("Could not add the gateway check to the 47 session")
    source = gateway_script() if gateway_source is None else gateway_source
    return f"GATEWAY_SOURCE = {source!r}\n" + read_only.replace(marker, marker + GATEWAY_BRANCH, 1)


def serve(args):
    allow = queries()
    log = EventLog(args.log)
    read_only = remote_script()
    path = f"{args.source}/relay.py"
    aurora = shlex.join((str(args.python), "-B", path, "listen", "--seconds", str(args.seconds)))
    encoded = base64.b64encode(read_only.encode("utf-8")).decode("ascii")
    pg = shlex.join(("python3", "-u", "-c", f"exec(__import__('base64').b64decode('{encoded}'))"))
    options = dict(stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                   creationflags=CREATE_NO_WINDOW)
    log("serve_start", allowlist=len(allow))
    remote = open_remote([args.ssh, *SSH_OPTIONS, "aurora-mini-pomelox", aurora], options, log)
    if remote is None:
        log("serve_exit", rc=2, reason="aurora listener never became ready")
        return 2
    # Open the 47 session while Aurora prepares its first request; it is reopened if it dies.
    database = subprocess.Popen([args.ssh, *SSH_OPTIONS, "aliyun-new", pg], **options)
    served = failed = 0
    try:
        for line in iter(lambda: remote.stdout.readline(REQUEST_BYTES + 1), b""):
            started = time.monotonic()
            label = "?"
            try:
                packet = json.loads(line)
                label = "gateway" if packet == {"gateway": True} else statement_label(packet.get("sql", ""))
                if database is None or database.poll() is not None:
                    database = subprocess.Popen([args.ssh, *SSH_OPTIONS, "aliyun-new", pg], **options)
                result = respond(packet, allow, database, args.ssh, log)
            except (OSError, RuntimeError, ValueError, TypeError, KeyError, AttributeError,
                    subprocess.SubprocessError) as exc:
                result = {"exit_code": 2, "output": ""}
                stderr = getattr(exc, "stderr", None) or b""
                log("request_error", statement=label, error=type(exc).__name__, detail=str(exc)[:160],
                    stderr_tail=stderr.decode("utf-8", "replace")[-240:] if isinstance(stderr, bytes) else "")
                if database is not None and database.poll() is None:
                    database.terminate()
                database = None
            served += 1
            failed += result["exit_code"] != 0
            if result["exit_code"] != 0:
                log("request_failed", statement=label, exit_code=result["exit_code"],
                    seconds=round(time.monotonic() - started, 2))
            remote.stdin.write(json.dumps(result).encode("ascii") + b"\n")
            remote.stdin.flush()
        code = remote.wait(timeout=10)
        log("serve_exit", rc=0 if code == 0 else 2, served=served, failed=failed, listener_exit=code)
        return 0 if code == 0 else 2
    finally:
        if database is not None:
            database.stdin.close()
            if database.poll() is None:
                database.terminate()
        if remote.poll() is None:
            remote.terminate()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("listen", "serve"))
    parser.add_argument("--source")
    parser.add_argument("--python")
    parser.add_argument("--seconds", type=int, default=420)
    parser.add_argument("--ssh", default="ssh")
    parser.add_argument("--log", help="Windows-side JSON-lines diagnostics file (no SQL text or row data)")
    args = parser.parse_args()
    try:
        if args.mode == "listen":
            listen(args.seconds)
            return 0
        if not args.source or not args.python:
            parser.error("Windows requires the Aurora source and interpreter paths")
        return serve(args)
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError):
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
