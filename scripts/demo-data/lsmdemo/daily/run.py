"""Generate and reconcile one Shanghai business day of LSMDEMO data."""

import argparse
import json
import os
import signal
import stat
import sys
import time
import uuid
from contextlib import contextmanager
from datetime import date, datetime, timezone
from pathlib import Path
from zoneinfo import ZoneInfo

import model
import reads
from chain import DailyChain, LoginUnavailable, PILOT, require, save
from plan import InvalidPlan, validate
from relay import ReadbackUnavailable, WindowsReads
from schedule import FIRST_BUSINESS_DAY


HERE = Path(__file__).resolve().parent
DEFAULT_STATE = Path.home() / ".local/share/cretas-lsmdemo-daily"
SHANGHAI = ZoneInfo("Asia/Shanghai")
SECRETS = {"LSMDEMO_PREFLIGHT_PASSWORD", "LSMDEMO_QUALITY_PASSWORD"}


class NoSample(RuntimeError):
    pass


class ConfigurationError(RuntimeError):
    pass


class ScopeChanged(RuntimeError):
    pass


class StockConflict(RuntimeError):
    pass


class IncompleteDay(RuntimeError):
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
        for entity in ("sale", "purchase"):
            step = payload["chains"].get(key, {}).get(entity + "-order", {})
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


def check_scope(before, after, evidence):
    changes = {factory: {table: after[factory][table] - old for table, old in before[factory].items()
                         if after[factory][table] != old} for factory in reads.OUTSIDE}
    if any(changes.values()):
        evidence["outside_changes"] = {factory: changes for factory, changes in changes.items() if changes}
        raise ScopeChanged("outside-tenant table counts changed")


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
        response = control.mutation("equipment-alert", "/equipment-alerts", {
            "equipmentId": equipment, "alertType": "MAINTENANCE_REMINDER", "level": "INFO",
            "message": "LSMDEMO 合成演示设备巡检", "details": f"LSM-{control.day:%Y%m%d}-EVENT",
        }, entity="equipment_alert", readback="/equipment-alerts/{id}")
        require(response["equipmentId"] == equipment, "Equipment alert exact ID readback failed")
        results["equipment_alert"] = response["id"]
    return results


def business_run(db, state, day, evidence, *, execute):
    evidence["stage"] = "live_identity"
    directory = state / day.isoformat()
    master = PILOT["read_master"](state / "master-sample.json")
    control = DailyChain(directory / "control", day, 0, db, {"started": time.time()}, master, execute=execute)
    before = None
    try:
        control.login()
        evidence["factory_user_id"] = control.actor
        evidence["stage"] = "read_only_preflight"
        check_prior_days(state, day)
        before = reads.counts(db)
        check_keys(db, directory, day)
        control.preflight()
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
            runner = DailyChain(directory / key, day, ordinal, db, clock, pins)
            try:
                result = runner.execute_plan(item, catalog, mapping)
                evidence["chains"].append({key: result[key] for key in (
                    "key", "batch", "packs", "ar", "ap", "counts", "ids", "vouchers", "packaging_sources",
                    "raw_to_net_yield_pct", "rejected_boxes", "good_box_yield_pct")})
            finally:
                runner.session.close()
            check_scope(before, reads.counts(db), evidence)
        evidence["stage"] = "optional_events"
        evidence["event_ids"] = peripherals(control, plan, event_targets)
        evidence["stage"] = "smartbi_etl"
        evidence["etl"] = control.refresh_etl("daily-etl")
        evidence["facts"] = reads.facts(db, day, [row["batch"] for row in evidence["chains"]])
        rows = db.rows((HERE.parent / "p2r2-side-effects.sql").read_text(encoding="utf-8"),
                       {"started": str(clock["started"])}, database="smartbi_prod_db")
        require(len(rows) == 1 and rows[0]["kind"] == "llm_usage" and rows[0]["count"] == 0,
                "Cretas LLM audit did not read back zero")
        evidence["cretas_llm_count"] = rows[0]["count"]
        evidence["stage"] = "complete"
    finally:
        control.session.close()
        if before:
            after = reads.counts(db)
            evidence["before_counts"] = before
            evidence["after_counts"] = after
            check_scope(before, after, evidence)
            evidence["outside_counts_unchanged"] = True
    if evidence["stage"] == "complete":
        save(directory / "complete.json", {"run_id": evidence["run_id"], "facts": evidence["facts"]})


def finish(state, evidence, started, rc):
    evidence.update(exit_code=rc, elapsed_seconds=round(time.monotonic() - started, 3), chain_count=len(evidence["chains"]))
    save(state / f"status-{evidence['run_id']}.json", evidence)
    line = {key: evidence[key] for key in ("run_id", "business_date", "batch_count", "chain_count", "elapsed_seconds",
                                            "exit_code", "stage", "mode")}
    with (state / "ledger.jsonl").open("a", encoding="utf-8") as handle:
        handle.write(json.dumps(line, ensure_ascii=True) + "\n")
        handle.flush()
        os.fsync(handle.fileno())
    print(json.dumps(line, ensure_ascii=True), flush=True)
    return rc


def run(args):
    start = time.monotonic()
    day = args.date or datetime.now(SHANGHAI).date()
    state = args.state.expanduser().resolve()
    os.umask(0o077)
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    evidence = {"run_id": uuid.uuid4().hex, "factory_id": "LSMDEMO", "business_date": day.isoformat(),
                "mode": args.mode, "stage": "configuration", "started_at": datetime.now(timezone.utc).isoformat(),
                "batch_count": 0, "chains": [], "model": []}
    rc = 2
    if os.name == "posix" and (state.stat().st_uid != os.getuid() or stat.S_IMODE(state.stat().st_mode) != 0o700):
        print(json.dumps({**evidence, "exit_code": rc, "reason": "state directory must be owner-only"}), flush=True)
        return rc
    try:
        if args.mode == "probe":
            evidence["stage"] = "forced_local_model_probe"
            model.tags(args.probe_model_port)
            raise NoSample("diagnostic endpoint unexpectedly answered; no write path exists")
        if args.mode == "execute" and (sys.platform != "darwin" or state != DEFAULT_STATE.resolve()):
            raise ConfigurationError("production execution requires the Aurora runtime and canonical state directory")
        if args.mode == "execute" and (day < FIRST_BUSINESS_DAY or day != datetime.now(SHANGHAI).date()):
            raise NoSample("execute requires an eligible current Shanghai business date")
        if os.name != "posix":
            raise ConfigurationError("live runner requires a POSIX runtime")
        os.environ["TZ"] = "Asia/Shanghai"
        time.tzset()
        with admission(state):
            credentials(state)
            with WindowsReads(state) as db:
                business_run(db, state, day, evidence, execute=args.mode == "execute")
        rc = 0
    except (ScopeChanged, StockConflict, IncompleteDay) as error:
        rc = 1
        evidence["reason"] = str(error)
    except (ConfigurationError, LoginUnavailable, model.ModelUnavailable, NoSample, reads.EmptyFacts,
            ReadbackUnavailable) as error:
        evidence["reason"] = str(error)
    except Exception as error:
        rc = 1 if evidence["stage"] in {"model_plan", "pre_write_stock_check", "run_daily_chains",
                                       "optional_events", "smartbi_etl", "complete"} else 2
        evidence["reason"] = str(error) if isinstance(error, InvalidPlan) else type(error).__name__
    finally:
        for secret in SECRETS:
            os.environ.pop(secret, None)
        finish(state, evidence, start, rc)
    return rc


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("preflight", "execute", "scheduled", "probe"))
    parser.add_argument("--date", type=date.fromisoformat)
    parser.add_argument("--state", type=Path, default=DEFAULT_STATE)
    parser.add_argument("--probe-model-port", type=int, default=1)
    args = parser.parse_args()
    if args.mode == "scheduled":
        if args.date or args.state != DEFAULT_STATE:
            parser.error("scheduled runs use the current day and canonical state")
        now = datetime.now(SHANGHAI)
        if now.date() < FIRST_BUSINESS_DAY or now.hour != 23 or now.minute >= 56:
            return 0
        args.mode = "execute"

    def interrupted(_signum, _frame):
        raise NoSample("run interrupted")

    signal.signal(signal.SIGTERM, interrupted)
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
