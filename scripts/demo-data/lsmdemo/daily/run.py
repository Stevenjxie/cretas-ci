"""Generate and reconcile one Shanghai business day of LSMDEMO data."""

import argparse
import json
import os
import re
import signal
import stat
import sys
import time
import uuid
from contextlib import contextmanager
from datetime import date, datetime, timezone
from http.client import HTTPException
from pathlib import Path
from urllib.error import HTTPError
from zoneinfo import ZoneInfo

import model
import reads
from chain import DailyChain, DataProblem, LoginUnavailable, PILOT, check_request_scope, require, save
from plan import InvalidPlan, validate
from relay import ReadbackUnavailable, WindowsReads
from schedule import DAILY_TIME, FIRST_BUSINESS_DAY


HERE = Path(__file__).resolve().parent
DEFAULT_STATE = Path.home() / ".local/share/cretas-lsmdemo-daily"
SHANGHAI = ZoneInfo("Asia/Shanghai")
IS_POSIX = os.name == "posix"
SECRETS = {"LSMDEMO_PREFLIGHT_PASSWORD", "LSMDEMO_QUALITY_PASSWORD"}
UNAVAILABLE_EVENT_APIS = {
    "cold_chain": "No factory-scoped API to submit temperature readings that can produce a cold-chain alert",
    "attendance": "No factory-scoped API to create a late/missing-punch exception for a selected worker and day",
}


class NoSample(RuntimeError):
    pass


class ConfigurationError(RuntimeError):
    pass


class StockConflict(DataProblem):
    pass


class IncompleteDay(DataProblem):
    pass


def private_file(path):
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600 or info.st_uid != os.getuid():
        raise ConfigurationError("private input must be an owner-only regular file")
    return path.read_text(encoding="utf-8")


def credentials(state):
    pairs = [line.partition("=") for line in private_file(state / "credentials.env").splitlines() if line]
    if len(pairs) != len(SECRETS) or {key for key, _, _ in pairs} != SECRETS or not all(sep and value for _, sep, value in pairs):
        raise ConfigurationError("required factory credentials are missing")
    for key, _, value in pairs:
        os.environ[key] = value


@contextmanager
def admission(state):
    import fcntl

    with (state / "run.lock").open("a", encoding="utf-8") as handle:
        try:
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise NoSample("another daily job is already active") from None
        yield


def known_documents(state, day):
    prefix = f"LSM-{day:%Y%m%d}-"
    known = set()
    pending = set()
    for manifest in state.glob(prefix + "[0-9][0-9]/p2-created-ids.json"):
        payload = json.loads(manifest.read_text(encoding="utf-8"))
        key = manifest.parent.name
        require(payload["factory_id"] == "LSMDEMO" and payload["key"] == key, "Mismatched day checkpoint")
        for entity, checkpoint in (("sale", "sales-order"), ("purchase", "purchase-order")):
            step = payload["chains"].get(key, {}).get(checkpoint, {})
            if ident := step.get("returned_id"):
                known.add((key, entity, ident))
            elif step.get("status") == "pending":
                pending.add((key, entity))
    return known, pending


def check_keys(db, directory, day):
    live = reads.key_owners(db, f"LSM-{day:%Y%m%d}-")
    known, pending = known_documents(directory, day)
    actual = {(row["key"], row["entity"], row["id"]) for row in live}
    if actual and not (known or pending or (directory / "plan.json").exists()):
        raise NoSample("the historical mainline already populated this day")
    unknown = actual - known
    pairs = {(key, entity) for key, entity, _ in unknown}
    require(known <= actual and len(unknown) == len(pairs) and pairs <= pending,
            "A daily sale or purchase key has no matching durable checkpoint")
    return actual


def check_prior_days(state, day):
    for directory in state.glob("[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]"):
        if directory.name >= day.isoformat() or (directory / "complete.json").exists():
            continue
        if any(directory.glob("*/p2-created-ids.json")):
            raise IncompleteDay(f"Prior day {directory.name} has unresolved business checkpoints")


AUDIT_WINDOWS = "llm-audit-windows.json"


def open_audit_window(directory):
    """Record when this execute attempt starts writing so the LLM audit covers only generator time.

    The old audit started at the persisted plan time and had no end. A same-day replay therefore
    counted LSMDEMO's own scheduled llm_api.chat traffic (20:00 Shanghai) and demo-user questions
    between the plan and the replay, which is not something this generator caused (11-29).
    """
    path = directory / AUDIT_WINDOWS
    windows = json.loads(path.read_text(encoding="utf-8")) if path.exists() else []
    require(isinstance(windows, list) and all(isinstance(item, dict) and type(item.get("started")) is int
                                              for item in windows), "LLM audit window file is invalid")
    started = int(time.time())
    for window in windows:
        # An attempt killed before its finally block still ended before this one took the lock.
        window.setdefault("ended", started)
    windows.append({"started": started})
    save(path, windows)
    return windows


def close_audit_window(directory, windows):
    if windows and "ended" not in windows[-1]:
        windows[-1]["ended"] = int(time.time()) + 1
        save(directory / AUDIT_WINDOWS, windows)


def llm_audit(db, windows):
    """Count Cretas LLM rows for LSMDEMO inside every execute window of this business day."""
    total = 0
    for window in windows:
        require(type(window.get("ended")) is int and window["ended"] >= window["started"],
                "LLM audit window was never closed")
        rows = db.rows((HERE / "llm-audit.sql").read_text(encoding="utf-8"),
                       {"started": str(window["started"]), "ended": str(window["ended"])}, database="smartbi_prod_db")
        if not rows:
            raise NoSample("Cretas LLM audit returned zero rows")
        require(len(rows) == 1 and rows[0]["kind"] == "llm_usage", "Cretas LLM audit returned an unexpected row")
        total += rows[0]["count"]
    return total


def check_scope(before, after, evidence):
    changes = {factory: {table: after[factory][table] - old for table, old in before[factory].items()
                         if after[factory][table] != old} for factory in reads.OUTSIDE}
    if any(changes.values()):
        evidence["outside_changes"] = {factory: changes for factory, changes in changes.items() if changes}
    check_request_scope(evidence.get("write_requests", []))


def check_app_clock(db, clock, evidence):
    live = db.gateway()
    evidence["app_clock"] = live
    require(live["app_business_date"] == clock["day"], "Application and database business dates differ")


def check_workshop_packaging(db, master, evidence):
    stock = reads.workshop_packaging(db, master["packagingId"])
    evidence["workshop_packaging_baseline"] = stock
    if not stock["warehouse_id"]:
        raise StockConflict("No scoped workshop warehouse for packaging")


def peripherals(control, plan, event_targets):
    results = {}
    events = plan.get("events", {})
    require(set(events) <= {"equipment"}, "Optional events require an authorized product write route")
    if "equipment" in events:
        require(reads.equipment_alerts_are_local(control.db), "Equipment alerts would send an external device push")
        equipment = int(event_targets["equipment"][events["equipment"]])
        # The control connection may have idled through every batch. A create cannot be retried on disconnect.
        control.session.close()
        response = control.mutation("equipment-alert", "/equipment-alerts", {
            "equipmentId": equipment, "alertType": "MAINTENANCE_REMINDER", "level": "INFO",
            "message": "LSMDEMO 合成演示设备巡检", "details": f"LSM-{control.day:%Y%m%d}-EVENT",
        }, entity="equipment_alert", readback="/equipment-alerts/{id}")
        require(response["equipmentId"] == equipment, "Equipment alert exact ID readback failed")
        results["equipment_alert"] = response["id"]
    return results


def business_run(db, state, day, evidence, *, execute):
    evidence["stage"] = "live_identity"
    evidence["unavailable_event_apis"] = UNAVAILABLE_EVENT_APIS
    directory = state / day.isoformat()
    master = PILOT["read_master"](state / "master-sample.json")
    requests = evidence.setdefault("write_requests", [])
    control = DailyChain(directory / "control", day, 0, db, {"started": time.time()}, master,
                         execute=execute, write_requests=requests)
    before = None
    windows = []
    if execute:
        directory.mkdir(parents=True, exist_ok=True)
        windows = open_audit_window(directory)
    try:
        control.login()
        evidence["factory_user_id"] = control.actor
        evidence["stage"] = "read_only_preflight"
        check_prior_days(state, day)
        before = reads.counts(db)
        check_keys(db, directory, day)
        control.preflight()
        evidence["workflow"] = control.workflow
        price, purchases = control.supplier_inputs()
        require(price * 96 < 5000, "Sales approval threshold may be exceeded")
        demands = {item["materialTypeId"]: item["quantity"] for item in purchases}
        clock, catalog, mapping, event_targets, history = reads.load_catalog(
            db, master, control.materials, demands, control.supplier_ids)
        evidence["server_business_date"] = clock["day"]
        if execute and clock["day"] != day.isoformat():
            raise NoSample("wait for the requested Shanghai business date before running it")
        control.period_open()
        control.login("lsmdemo_quality_insp", "quality_inspector", "LSMDEMO_QUALITY_PASSWORD")
        control.login()
        check_app_clock(db, clock, evidence)
        check_workshop_packaging(db, master, evidence)
        if not execute:
            evidence["smartbi_status"] = control.smartbi()["lastStatus"]
            evidence["catalog_counts"] = {key: len(catalog[key]) for key in
                                          ("skus", "customers", "suppliers", "materials", "production_lines", "employees")}
            evidence["stage"] = "preflight_complete"
            return
        evidence["stage"] = "model_plan"
        plan_file = directory / "plan.json"
        if plan_file.exists():
            envelope = json.loads(plan_file.read_text(encoding="utf-8"))
            evidence["model"] = envelope["model"]
            plan = validate(envelope["plan"], day, catalog)
            require(envelope["mapping"] == mapping and envelope["event_targets"] == event_targets,
                    "Master names or IDs changed since the plan was persisted")
            require(type(envelope["started"]) is int and 0 < envelope["started"] <= clock["started"],
                    "Persisted model audit start time is invalid")
            clock["started"] = envelope["started"]
        else:
            plan = model.generate(day, catalog, history, evidence["model"])
            clock["started"] = int(clock["started"])
            save(plan_file, {"plan": plan, "model": evidence["model"], "mapping": mapping,
                             "event_targets": event_targets, "started": clock["started"]})
        evidence["batch_count"] = len(plan["batches"])
        evidence["stage"] = "pre_write_stock_check"
        check_app_clock(db, clock, evidence)
        check_keys(db, directory, day)
        check_workshop_packaging(db, master, evidence)
        evidence["stage"] = "run_daily_chains"
        for ordinal, item in enumerate(plan["batches"], 1):
            key = f"LSM-{day:%Y%m%d}-{ordinal:02d}"
            pins = {**master, "productId": mapping["sku"][item["sku"]], "supplierId": mapping["supplier"][item["supplier"]],
                    "customerId": mapping["customer"][item["customer"]]}
            runner = DailyChain(directory / key, day, ordinal, db, clock, pins, write_requests=requests)
            try:
                result = runner.execute_plan(item, catalog, mapping)
                evidence["chains"].append({key: result[key] for key in (
                    "key", "batch", "packs", "ar", "ap", "counts", "ids", "vouchers", "packaging_sources",
                    "raw_to_net_yield_pct", "rejected_boxes", "good_box_yield_pct")})
            finally:
                runner.session.close()
        evidence["stage"] = "optional_events"
        evidence["event_ids"] = peripherals(control, plan, event_targets)
        evidence["stage"] = "smartbi_etl"
        evidence["etl"] = control.refresh_etl("daily-etl")
        evidence["facts"] = reads.facts(db, day, [row["batch"] for row in evidence["chains"]])
        close_audit_window(directory, windows)
        evidence["llm_audit_windows"] = windows
        count = llm_audit(db, windows)
        require(count == 0, "Cretas LLM audit did not read back zero")
        evidence["cretas_llm_count"] = count
        evidence["stage"] = "complete"
    finally:
        control.session.close()
        if windows:
            close_audit_window(directory, windows)
        check_request_scope(requests)
        if before:
            evidence["before_counts"] = before
            failed = sys.exc_info()[0] is not None
            try:
                after = reads.counts(db)
            except ReadbackUnavailable:
                if not failed:
                    raise
                evidence["after_counts_unavailable"] = True
            else:
                evidence["after_counts"] = after
                check_scope(before, after, evidence)
    if evidence["stage"] == "complete":
        save(directory / "complete.json", {"run_id": evidence["run_id"], "facts": evidence["facts"]})


def check_state(state):
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = state.lstat()
    if not stat.S_ISDIR(info.st_mode) or (
            os.name == "posix" and (info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700)):
        raise ConfigurationError("state directory must be owner-only")


def open_ledger(state):
    check_state(state)
    fd = os.open(state / "ledger.jsonl", os.O_WRONLY | os.O_APPEND | os.O_CREAT | getattr(os, "O_NOFOLLOW", 0), 0o600)
    return os.fdopen(fd, "a", encoding="utf-8")


def finish(state, ledger, evidence, started, rc):
    evidence.update(exit_code=rc, elapsed_seconds=round(time.monotonic() - started, 3), chain_count=len(evidence["chains"]))
    try:
        save(state / f"status-{evidence['run_id']}.json", evidence)
    except OSError:
        rc = rc or 2
        evidence.update(exit_code=rc, reason=evidence["reason"] + " (status file unavailable)")
    line = {key: evidence[key] for key in ("run_id", "business_date", "batch_count", "chain_count", "elapsed_seconds",
                                            "exit_code", "stage", "mode", "reason")}
    record = json.dumps(line, ensure_ascii=True)
    ledger.write(record + "\n")
    ledger.flush()
    os.fsync(ledger.fileno())
    print(record, flush=True)
    return rc


def measure_job(args, state, day, now, evidence):
    if args.mode == "scheduled":
        if args.date or args.state != DEFAULT_STATE:
            raise ConfigurationError("scheduled runs use the current day and canonical state")
        if day < FIRST_BUSINESS_DAY or now.hour != DAILY_TIME.hour:
            evidence["stage"] = "schedule_skipped"
            return "outside the Shanghai schedule window"
        evidence["mode"] = "execute"
    if args.mode == "probe":
        evidence["stage"] = "forced_local_model_probe"
        model.tags(args.probe_model_port)
        raise NoSample("diagnostic endpoint unexpectedly answered; no write path exists")
    execute = evidence["mode"] == "execute"
    if execute and (sys.platform != "darwin" or state.resolve() != DEFAULT_STATE.resolve()):
        raise ConfigurationError("production execution requires the Aurora runtime and canonical state directory")
    if execute and (day < FIRST_BUSINESS_DAY or day != now.date()):
        raise NoSample("execute requires an eligible current Shanghai business date")
    if not IS_POSIX:
        raise ConfigurationError("live runner requires a POSIX runtime")
    os.environ["TZ"] = "Asia/Shanghai"
    time.tzset()
    with admission(state):
        credentials(state)
        with WindowsReads(state) as db:
            business_run(db, state, day, evidence, execute=execute)
    return "completed"


def run(args, configuration_error=None):
    start = time.monotonic()
    now = datetime.now(SHANGHAI)
    day = args.date or now.date()
    os.umask(0o077)
    evidence = {"run_id": uuid.uuid4().hex, "factory_id": "LSMDEMO", "business_date": day.isoformat(),
                "mode": args.mode, "stage": "configuration", "started_at": datetime.now(timezone.utc).isoformat(),
                "batch_count": 0, "chains": [], "model": []}
    try:
        state = args.state.expanduser().absolute()
        ledger = open_ledger(state)
    except (OSError, ConfigurationError, RuntimeError) as error:
        configuration_error = ConfigurationError(
            str(error) if isinstance(error, ConfigurationError) else "requested state or ledger is unavailable")
        state = DEFAULT_STATE.with_name(DEFAULT_STATE.name + "-failures")
        ledger = open_ledger(state)

    rc = 2
    try:
        if configuration_error:
            raise configuration_error
        evidence["reason"] = measure_job(args, state, day, now, evidence)
        rc = 0
    except (Exception, KeyboardInterrupt) as error:
        # Legacy chain assertions use RuntimeError/ValueError. Once the live identity
        # is established, preflight data failures are also business failures.
        if isinstance(error, (DataProblem, InvalidPlan)):
            rc = 1
        elif not isinstance(error, (ConfigurationError, LoginUnavailable, model.ModelUnavailable, NoSample, reads.EmptySample,
                                    ReadbackUnavailable, OSError, HTTPException, KeyboardInterrupt)):
            rc = 1 if evidence["stage"] in {"read_only_preflight", "model_plan", "pre_write_stock_check",
                                           "run_daily_chains", "optional_events", "smartbi_etl", "complete"} else 2
        evidence["reason"] = failure_reason(error)
    finally:
        for secret in SECRETS:
            os.environ.pop(secret, None)
    with ledger:
        return finish(state, ledger, evidence, start, rc)


def failure_reason(error):
    if isinstance(error, HTTPError):
        message = f"HTTP request failed with status {error.code}"
    else:
        message = str(error)
    secrets = [os.environ[key] for key in SECRETS if os.environ.get(key)]
    for value in sorted(secrets, key=len, reverse=True):
        message = message.replace(value, "[redacted]")
    message = re.sub(r"(?i)\bBearer\s+[^\s,'\"]+", "Bearer [redacted]", message)
    message = re.sub(r"(https?://[^\s?'\"]+)\?[^\s'\"]+", r"\1?[redacted]", message)
    return f"{type(error).__name__}: {message[:500] or 'no additional details'}"

class RunArguments(argparse.ArgumentParser):
    def error(self, message):
        raise ConfigurationError("invalid command-line arguments")


def main():
    parser = RunArguments(description=__doc__)
    parser.add_argument("mode", choices=("preflight", "execute", "scheduled", "probe"))
    parser.add_argument("--date", type=date.fromisoformat)
    parser.add_argument("--state", type=Path, default=DEFAULT_STATE)
    parser.add_argument("--probe-model-port", type=int, default=1)
    args = argparse.Namespace(mode="invalid")
    try:
        parser.parse_args(namespace=args)
    except ConfigurationError as error:
        return run(args, error)

    def interrupted(_signum, _frame):
        raise NoSample("run interrupted")

    signal.signal(signal.SIGTERM, interrupted)
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
