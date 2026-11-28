#!/usr/bin/env bash
set -euo pipefail
umask 077

scripts=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
backup=/www/wwwroot/cretas/backups/lsmdemo_rebuild_20261127
[[ $(id -u) == 0 && $# == 1 && $1 == --rollback ]] || exit 2
cd -- "$backup"
sha256sum -c SHA256SUMS

for db in cretas_prod_db smartbi_prod_db; do
    # Render the archive completely before opening the transaction. A failed
    # pg_restore must never get as far as a successful psql verification.
    replay=$(mktemp "$backup/.replay.XXXXXXXX")
    trap 'rm -f -- "$replay"' EXIT
    env -i PATH=/usr/bin:/bin pg_restore --exit-on-error --no-owner --no-privileges --file "$replay" "$db.dump"
    {
        printf '%s\n' 'BEGIN;' "SET LOCAL lock_timeout = '2s';" "SET LOCAL statement_timeout = '90s';" \
            "SET LOCAL idle_in_transaction_session_timeout = '30s';" \
            'ALTER SCHEMA lsmdemo_rebuild_20261127 RENAME TO lsmdemo_rebuild_20261127_original;'
        # Only the archive preamble occurs before the first object marker.
        sed -E '/^-- Name: /,$! s/^SET (lock_timeout|statement_timeout|idle_in_transaction_session_timeout|transaction_timeout) = 0;$/-- preserve transaction timeout/' "$replay"
        cat -- "$scripts/restore-check.sql"
    } | sudo -u postgres env -i PATH=/usr/bin:/bin psql --host=/var/run/postgresql \
         --port=5432 --username=postgres -XqAt -v ON_ERROR_STOP=1 "$db" > "$db.restore.log" 2>&1
    grep -Eq "^RESTORE_VERIFIED db=$db tables=[1-9][0-9]* rows=[1-9][0-9]* differences=0$" "$db.restore.log"
    grep -Fxq "ROLLBACK_VERIFIED db=$db" "$db.restore.log"
    cat -- "$db.restore.log"
    rm -- "$replay"
    trap - EXIT
done
