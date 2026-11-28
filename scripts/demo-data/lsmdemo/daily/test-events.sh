#!/usr/bin/env bash
set -euo pipefail

here=$(cd -- "$(dirname -- "$0")" && pwd)
if [[ ${1:-} != inside ]]; then
    exec pg_virtualenv bash "$0" inside
fi
[[ ${PGHOST:-} == localhost && ${PGDATABASE:-} == postgres && -n ${PGPORT:-} ]]
[[ $(psql -XqAt -c 'SHOW config_file') == */regress/postgresql.conf ]]
createdb cretas_prod_db
export PGDATABASE=cretas_prod_db
psql -Xq -v ON_ERROR_STOP=1 -f "$here/../test_p2r3_peripheral_fixture.sql"
psql -Xq -v ON_ERROR_STOP=1 -f "$here/test-events-fixture.sql"
day=$(psql -XqAt -c "SELECT (now() AT TIME ZONE 'Asia/Shanghai')::date")
execute() {
    psql -XqAt -v ON_ERROR_STOP=1 -v "day=$day" -v "actor=$1" -v "cold=$2" -v "employee=$3" -f "$here/events.sql"
}
first=$(execute 1765 2 1765)
[[ $first == *'"cold_chain_alert": 1'* && $first == *'"attendance_exception": 1'* ]]
[[ $(execute 1765 2 1765) == "$first" ]]
if execute 7777 2 1765 >/dev/null 2>&1 || execute 1765 5 1765 >/dev/null 2>&1 || execute 1765 2 7777 >/dev/null 2>&1; then
    echo 'A cross-tenant event input was accepted' >&2
    exit 1
fi
psql -Xq -v ON_ERROR_STOP=1 -c "INSERT INTO cold_chain_temp_readings (factory_id, equipment_id, recorded_at, temperature) VALUES ('LSMDEMO', 3, '$day'::date, -20)"
if execute 1765 3 none >/dev/null 2>&1; then
    echo 'A pre-existing unowned reading was accepted' >&2
    exit 1
fi
[[ $(psql -XqAt -c "SELECT concat((SELECT count(*) FROM cold_chain_alerts), ':', (SELECT count(*) FROM attendance_exceptions), ':', (SELECT count(*) FROM cold_chain_temp_readings WHERE factory_id = 'F006' AND temperature = 3.10))") == 1:1:1 ]]
printf 'PASS PostgreSQL events: replay, foreign actor/device/employee, existing reading and outside-tenant sentinel\n'
