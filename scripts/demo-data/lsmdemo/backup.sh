#!/usr/bin/env bash
set -euo pipefail
umask 077

scripts=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
backup=/www/wwwroot/cretas/backups/lsmdemo_rebuild_20261127
schema=lsmdemo_rebuild_20261127
databases=(cretas_prod_db smartbi_prod_db)
local_pg=(sudo -u postgres env -i PATH=/usr/bin:/bin)
connection=(--host=/var/run/postgresql --port=5432 --username=postgres)

[[ $(id -u) == 0 && $# == 1 && $1 == --tenant-proof-LSMDEMO ]] || {
    echo 'Run on the production database host after fresh LSMDEMO login proof.' >&2
    exit 2
}

# Fresh directory only. A partial run keeps its artifacts for investigation.
mkdir -m 700 -- "$backup"
for db in "${databases[@]}"; do
    # Quiet mode omits psql command tags from the CSV. Stderr stays server-side.
    "${local_pg[@]}" psql "${connection[@]}" -Xq -v ON_ERROR_STOP=1 -v commit_snapshot=1 "$db" < "$scripts/capture.sql" \
        > "$backup/$db.rows.csv.partial" 2> "$backup/$db.capture.log"
    mv -- "$backup/$db.rows.csv.partial" "$backup/$db.rows.csv"
    "${local_pg[@]}" pg_dump "${connection[@]}" -Fc --no-acl --no-owner --lock-wait-timeout=5s --schema "$schema" "$db" \
        > "$backup/$db.dump.partial" 2> "$backup/$db.dump.log"
    test -s "$backup/$db.dump.partial"
    mv -- "$backup/$db.dump.partial" "$backup/$db.dump"
done

cd -- "$backup"
sha256sum -- cretas_prod_db.dump cretas_prod_db.rows.csv smartbi_prod_db.dump smartbi_prod_db.rows.csv > SHA256SUMS
sha256sum -c SHA256SUMS
printf 'BACKUP_COMPLETE %s\n' "$backup"
