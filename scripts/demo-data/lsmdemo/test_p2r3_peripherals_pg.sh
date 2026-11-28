#!/usr/bin/env bash
set -euo pipefail

if [[ $# == 0 ]]; then
  exec pg_virtualenv -t -v 17 -o 'lsmdemo.fixture=on' bash "$0" --disposable-cluster
fi
[[ "$1" == --disposable-cluster && "${PGHOST:-}" == localhost && "${PGPORT:-}" =~ ^[0-9]+$ ]]
[[ "$(psql -XqAt -d postgres -c 'SHOW lsmdemo.fixture')" == on ]]
cd "$(dirname "$0")"
createdb cretas_prod_db
psql -Xq -v ON_ERROR_STOP=1 -d cretas_prod_db -f test_p2r3_peripheral_fixture.sql

psql -XqAt -d cretas_prod_db -f p2r3-device-history.sql >/dev/null
[[ "$(psql -XqAt -d cretas_prod_db -c "SELECT count(*) FROM cold_chain_temp_readings")" == 1 ]]
first="$(psql -XqAt -d cretas_prod_db -v commit_history=true -f p2r3-device-history.sql)"
second="$(psql -XqAt -d cretas_prod_db -v commit_history=true -f p2r3-device-history.sql)"
[[ "$first" == *device_history_committed* && "$second" == *device_history_committed* ]]
[[ "$(psql -XqAt -d cretas_prod_db -c "SELECT count(*) FILTER (WHERE factory_id='LSMDEMO'), count(*) FILTER (WHERE alert_sent), count(*) FILTER (WHERE factory_id='F006') FROM cold_chain_temp_readings")" == '4320|40|1' ]]
[[ "$(psql -XqAt -d cretas_prod_db -c "SELECT count(*) FROM cold_chain_alerts WHERE factory_id='LSMDEMO' AND status='RESOLVED'")" == 20 ]]
[[ "$(psql -XqAt -d cretas_prod_db -c "SELECT count(*) FROM equipment_alerts WHERE factory_id='LSMDEMO' AND status='RESOLVED'")" == 24 ]]

first_shift="$(psql -XqAt -d cretas_prod_db -v commit_shifts=true -f p2r3-shifts.sql)"
second_shift="$(psql -XqAt -d cretas_prod_db -v commit_shifts=true -f p2r3-shifts.sql)"
[[ "$first_shift" == *shift_rows* && "$second_shift" == *'"ids": [], "kind": "shift_added"'* ]]
[[ "$(psql -XqAt -d cretas_prod_db -c "SELECT count(*) FILTER (WHERE factory_id='LSMDEMO'), count(*) FILTER (WHERE id='EXISTING-LSM-DAY'), count(*) FILTER (WHERE id='UNRELATED-DAY') FROM attendance_shifts")" == '3|1|1' ]]

psql -Xq -d cretas_prod_db -c "UPDATE cold_chain_temp_readings SET temperature=temperature+1 WHERE factory_id='LSMDEMO' AND equipment_id=2 AND recorded_at=TIMESTAMP '2026-06-01 00:05'"
if psql -XqAt -d cretas_prod_db -v commit_history=true -f p2r3-device-history.sql >/dev/null 2>&1; then
  echo 'FAIL: a colliding historical reading was accepted'
  exit 1
fi
echo 'PERIPHERAL_SQL_PASS device IDs, repeatability, collision guard, shifts, outside-tenant preservation'

period_after_dry="$(psql -XqAt -d cretas_prod_db -v period=lsm-sep -v month=9 -v expected=none -f p2r3-period-open.sql)"
[[ "$period_after_dry" == *opened_pending_period* ]]
[[ "$(psql -XqAt -d cretas_prod_db -c "SELECT status FROM accounting_periods WHERE id='lsm-sep'")" == PENDING_CLOSE ]]
for target in 'lsm-sep:9' 'lsm-oct:10' 'f006-sep:9'; do
  IFS=: read -r period month <<< "$target"
  expected="$(psql -XqAt -d cretas_prod_db -c "SELECT md5(to_jsonb(p)::text) FROM accounting_periods p WHERE id='$period'")"
  if [[ "$period" == lsm-sep ]]; then
    expected=obsolete-hash
  fi
  if psql -XqAt -d cretas_prod_db -v apply=true -v period="$period" -v month="$month" -v expected="$expected" -f p2r3-period-open.sql >/dev/null 2>&1; then
    echo "FAIL: an invalid period transition was accepted for $period"
    exit 1
  fi
done
before_hash="$(psql -XqAt -d cretas_prod_db -c "SELECT md5(to_jsonb(p)::text) FROM accounting_periods p WHERE id='lsm-sep'")"
psql -XqAt -d cretas_prod_db -v apply=true -v period=lsm-sep -v month=9 -v expected="$before_hash" -f p2r3-period-open.sql >/dev/null
[[ "$(psql -XqAt -d cretas_prod_db -c "SELECT string_agg(status,',' ORDER BY id) FROM accounting_periods")" == 'PENDING_CLOSE,PENDING_CLOSE,OPEN' ]]
echo 'PERIOD_PREDICATE_PASS exact before hash, tenant isolation, active approval refusal'
