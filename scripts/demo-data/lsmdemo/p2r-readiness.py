"""Read-only production checks for the LSMDEMO historical-data run."""

import argparse
import os
import re
import runpy
from pathlib import Path


def check_api(preflight):
    emit, payload, request_json = (preflight[name] for name in ("emit", "payload", "request_json"))
    factory, username = preflight["FACTORY"], preflight["USER"]
    status, body = request_json("/api/mobile/auth/unified-login", login_body={
        "username": username, "password": os.environ["LSMDEMO_PREFLIGHT_PASSWORD"],
    })
    login = payload(body)
    if status != 200 or not isinstance(login, dict) or not body.get("success"):
        raise SystemExit("Unable to establish the factory admin session")
    actor = login.get("actorType")
    if (login.get("factoryId"), login.get("username"), login.get("role")) != (
        factory, username, "factory_super_admin",
    ) or actor not in (None, "FACTORY_USER") or not login.get("accessToken"):
        raise SystemExit("Unexpected login identity")
    bearer = login["accessToken"]
    status, body = request_json("/api/mobile/auth/me", bearer=bearer)
    member = payload(body)
    if status != 200 or not isinstance(member, dict) or not body.get("success") or (
        member.get("factoryId"), member.get("username"), member.get("id"), member.get("roleCode")
    ) != (factory, username, login.get("userId"), "factory_super_admin"):
        raise SystemExit("The authenticated user is not the expected LSMDEMO member")
    emit("authenticated_factory_user", factory_id=member["factoryId"], username=member["username"],
         actor_type=actor, user_id=member["id"], role=member["roleCode"], http_status=status)

    # The ETL trigger and its paired status route must both be serviced by the live API.
    status, body = request_json(f"/api/smartbi/factory/etl/status?factoryId={factory}", bearer=bearer)
    result = payload(body)
    if not isinstance(result, dict):
        result = body if isinstance(body, dict) else {}
    count_fields = ("factProductionBatch", "aggFactoryBatchDaily")
    counts = result.get("rowCounts")
    ready = (status == 200 and result.get("factoryId") == factory and isinstance(counts, dict)
             and all(type(counts.get(key)) is int and counts[key] >= 0 for key in count_fields))
    emit("smartbi_etl_status", factory_id=factory, http_status=status, ready=ready,
         last_status=result.get("lastStatus") if ready else None,
         row_counts={key: counts[key] for key in count_fields} if ready else None)
    for resource in ("equipment", "alerts"):
        status, body = request_json(f"/api/mobile/{factory}/cold-chain/{resource}", bearer=bearer)
        rows = payload(body)
        readable = status == 200 and isinstance(rows, list) and all(
            isinstance(row, dict) and row.get("factoryId", factory) == factory for row in rows
        )
        emit("cold_chain_read", resource=resource, http_status=status,
             returned_rows=len(rows) if readable else None)
        ready = ready and readable
    return 0 if ready else 1


def check_cold_chain_artifact(preflight):
    controller = "ColdChainExposureController"
    scheduler = "ColdChainMonitoringScheduler"
    bytecode = preflight["read_live_bytecode"]({
        controller: f"controller/{controller}",
        scheduler: f"scheduler/{scheduler}",
    }, verbose=True)
    routes = re.findall(
        r"org\.springframework\.web\.bind\.annotation\.(Get|Post|Put|Delete|Patch)Mapping\(\s+"
        r'value=\["([^"]+)"\]', bytecode[controller],
    )
    if not routes:
        raise SystemExit("No cold-chain HTTP mappings found in the running controller")
    preflight["emit"]("cold_chain_controller", routes=[{
        "method": method.upper(), "path": path,
    } for method, path in routes])
    preflight["record_methods"](bytecode[scheduler], "cold_chain_selects_recent_readings", [
        "LocalDateTime.now:", "LocalDateTime.minusMinutes:",
        "ColdChainTempReadingRepository.findByEquipmentIdAndRecordedAtAfterOrderByRecordedAtAsc:",
    ], signature_contains=" checkSingleEquipment(")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("check", choices=("api", "cold-chain-artifact"))
    args = parser.parse_args()
    preflight = runpy.run_path(str(Path(__file__).with_name("p2-preflight.py")))
    return check_api(preflight) if args.check == "api" else check_cold_chain_artifact(preflight)


if __name__ == "__main__":
    raise SystemExit(main())
