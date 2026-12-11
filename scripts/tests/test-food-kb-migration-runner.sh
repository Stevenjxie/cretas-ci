#!/usr/bin/env bash
# GUARDS=scripts/migrations/apply-food-kb-migrations.sh,backend/python/food_kb/database/migrations/**,scripts/ci/run-with-test-postgres.sh
#
# Runs the REAL scripts/migrations/apply-food-kb-migrations.sh against a
# disposable PostgreSQL cluster (scripts/ci/run-with-test-postgres.sh).
# Nothing of the runner is stubbed except `sudo -u postgres`, which is replaced
# by a shim that execs the real psql against the disposable cluster.
#
# Guarded behaviour (B585, red-line review P1-1):
#   1. prod (cretas_prod_db): the three legacy files that were applied by hand
#      are only REGISTERED as `historical`; their SQL is not executed again
#      (no ACCESS EXCLUSIVE lock, no RLS policy drop/recreate).
#   2. prod refuses to register when the structure is missing or has drifted
#      (missing column, dropped policy, FORCE RLS off, missing table); the
#      whole transaction rolls back, so no ledger table is left behind.
#   3. Reruns are stable (ledger rows and applied_at unchanged).
#   4. test (cretas_db): legacy files are executed and recorded as `executed`.
#   5. `--env all`: test runs first; if it fails prod is not attempted and the
#      runner says so.
#   6. New files: executed on both environments; any error rolls everything
#      back; transaction control inside a new file is rejected; a changed
#      checksum of a recorded file is rejected.
#
# No PostgreSQL available => this test FAILS (the wrapper exits non-zero). It
# never skips: "not measured" must not read as green.
set -uo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
RUNNER="$ROOT_DIR/scripts/migrations/apply-food-kb-migrations.sh"
MIGRATIONS="$ROOT_DIR/backend/python/food_kb/database/migrations"
if [ -z "${CRETAS_WORKFLOW_PG_URL:-}" ]; then
    exec bash "$ROOT_DIR/scripts/ci/run-with-test-postgres.sh" bash "$0"
fi

pass=0
fail() { echo "FAIL: $*" >&2; exit 1; }
ok() { pass=$((pass + 1)); echo "  ok - $*"; }

# ---- isolation: only ever touch a loopback, non-default-port, disposable cluster ----
[[ "$CRETAS_WORKFLOW_PG_URL" =~ ^jdbc:postgresql://127\.0\.0\.1:([0-9]+)/cretas_workflow_verify_test$ ]] \
    || fail "refusing to run: CRETAS_WORKFLOW_PG_URL is not the disposable CI database: $CRETAS_WORKFLOW_PG_URL"
port="${BASH_REMATCH[1]}"
[ "$port" != 5432 ] || fail "refusing to run against the default PostgreSQL port 5432"
export PGHOST=127.0.0.1 PGPORT="$port" PGUSER="${CRETAS_WORKFLOW_PG_USER:-cretas_ci}" PGDATABASE=postgres
unset PGPASSWORD PGSERVICE PGSERVICEFILE PGPASSFILE
command -v psql >/dev/null || fail "psql not found on PATH"
[ -f "$RUNNER" ] || fail "runner not found: $RUNNER"
echo "READING: RUNNER=${RUNNER#"$ROOT_DIR"/} PG_PORT=$port PG_VERSION=$(psql -X -At -d postgres -c 'SHOW server_version')"

q() { psql -X -q -At -v ON_ERROR_STOP=1 -d "$1" -c "$2"; }

# The runner hard-codes these two database names. A disposable cluster never
# has them at start; if they exist this is somebody's real database: stop.
existing=$(q postgres "SELECT count(*) FROM pg_database WHERE datname IN ('cretas_db','cretas_prod_db')") \
    || fail "cannot query the disposable cluster"
[ "$existing" = 0 ] || fail "refusing to run: cretas_db/cretas_prod_db already exist in this cluster (not disposable)"

tmp=$(mktemp -d)
cleanup() {
    q postgres "DROP DATABASE IF EXISTS cretas_db" >/dev/null 2>&1
    q postgres "DROP DATABASE IF EXISTS cretas_prod_db" >/dev/null 2>&1
    rm -rf -- "$tmp"
}
trap cleanup EXIT

# ---- the only stub: `sudo -u postgres psql ...` -> real psql on the disposable cluster ----
mkdir -p "$tmp/bin"
cat > "$tmp/bin/sudo" <<'SHIM'
#!/usr/bin/env bash
if [[ "${1:-} ${2:-} ${3:-}" != "-u postgres psql" ]]; then
    echo "sudo shim: unexpected invocation: $*" >&2
    exit 97
fi
shift 3
echo "psql $*" >> "$SUDO_SHIM_LOG"
exec psql "$@"
SHIM
chmod +x "$tmp/bin/sudo"
export SUDO_SHIM_LOG="$tmp/sudo.log"
: > "$SUDO_SHIM_LOG"

rc=0
run_runner() {   # run_runner <env> [migrations-dir]; sets rc, writes $tmp/out $tmp/err
    rc=0
    PATH="$tmp/bin:$PATH" bash "$RUNNER" --env "$1" "${2:-$MIGRATIONS}" >"$tmp/out" 2>"$tmp/err" || rc=$?
}
show() { echo "--- stdout"; cat "$tmp/out"; echo "--- stderr"; cat "$tmp/err"; } >&2

fresh() {   # fresh <db> [docs] [feedback]: recreate with the pre-migration tables
    q postgres "DROP DATABASE IF EXISTS $1" || fail "drop $1"
    q postgres "CREATE DATABASE $1" || fail "create $1"
    if [ "${2:-docs}" = docs ]; then
        q "$1" "CREATE TABLE food_knowledge_documents(id int PRIMARY KEY, category varchar(64));
                INSERT INTO food_knowledge_documents VALUES (1, 'legacy')" || fail "seed documents in $1"
    fi
    if [ "${3:-feedback}" = feedback ]; then
        q "$1" "CREATE TABLE food_kb_feedback(id int, created_at timestamp, session_id text);
                CREATE TABLE food_kb_query_log(id int, created_at timestamp, session_id text)" || fail "seed feedback in $1"
    fi
}
apply_by_hand() {   # what was done on prod before the ledger existed (B582)
    local f
    for f in "$MIGRATIONS"/V*.sql; do
        psql -X -q -v ON_ERROR_STOP=1 -d "$1" -f "$f" >"$tmp/manual.log" 2>&1 \
            || { cat "$tmp/manual.log" >&2; fail "manual apply of ${f##*/} on $1"; }
    done
}
ledger() {   # NO_LEDGER | EMPTY | method:file,...
    if [ "$(q "$1" "SELECT to_regclass('public.food_kb_migrations') IS NULL")" = t ]; then echo NO_LEDGER; return; fi
    q "$1" "SELECT coalesce(string_agg(method || ':' || filename, ',' ORDER BY filename), 'EMPTY') FROM food_kb_migrations"
}
ledger_full() { q "$1" "SELECT filename, checksum, method, applied_at FROM food_kb_migrations ORDER BY filename"; }
# pg_policy OIDs change when a policy is dropped and recreated; relfilenode /
# column list would not. This is the observable for "legacy SQL ran again".
policy_oids() { q "$1" "SELECT coalesce(string_agg(oid::text, ',' ORDER BY polrelid, polname), 'NONE') FROM pg_policy"; }
structure_ok() {   # same facts the runner's catalog checks require, read independently
    q "$1" "SELECT (SELECT count(*) FROM information_schema.columns WHERE table_schema='public'
                      AND table_name='food_knowledge_documents'
                      AND column_name IN ('subcategory','factory_id','public_approved')) = 3
               AND (SELECT count(*) FROM pg_policies WHERE schemaname='public'
                      AND tablename IN ('food_kb_feedback','food_kb_query_log')) = 8
               AND (SELECT count(*) FROM pg_class WHERE relname IN ('food_kb_feedback','food_kb_query_log')
                      AND relrowsecurity AND relforcerowsecurity) = 2"
}

legacy=(V20260429_01_add_subcategory.sql
        V20260825_01_food_kb_feedback_tenant_isolation.sql
        V20261130_01_food_kb_document_owner.sql)
n_files=0
for f in "$MIGRATIONS"/V*.sql; do n_files=$((n_files + 1)); done
[ "$n_files" = 3 ] || fail "expected exactly the 3 legacy Food KB migrations in the repo, found $n_files. A new file must be added to this test's expectations (and is executed on prod, not registered)"
HIST="historical:${legacy[0]},historical:${legacy[1]},historical:${legacy[2]}"
EXEC="executed:${legacy[0]},executed:${legacy[1]},executed:${legacy[2]}"

# =====================================================================
# 1. prod, structure never applied: refuse, leave nothing behind
# =====================================================================
fresh cretas_prod_db
run_runner prod
[ "$rc" != 0 ] || { show; fail "1: prod without the legacy structure was accepted (rc=0)"; }
grep -Fq "postcondition missing: ${legacy[0]}" "$tmp/err" || { show; fail "1: refusal does not name the missing postcondition"; }
[ "$(ledger cretas_prod_db)" = NO_LEDGER ] || fail "1: a ledger was left behind after refusal: $(ledger cretas_prod_db)"
grep -Fq 'FAILED database=cretas_prod_db' "$tmp/err" || { show; fail "1: failure summary line missing"; }
ok "prod without legacy structure: rc=$rc, refused, no ledger"

# =====================================================================
# 2. prod, applied by hand: register 3 historical rows, execute nothing
# =====================================================================
fresh cretas_prod_db
apply_by_hand cretas_prod_db
[ "$(structure_ok cretas_prod_db)" = t ] || fail "2: fixture: manual apply did not produce the expected structure"
q cretas_prod_db "INSERT INTO food_knowledge_documents(id, category, factory_id, public_approved) VALUES (2, 'private', 'F_TEST', false)" \
    || fail "2: fixture insert"
before_policies=$(policy_oids cretas_prod_db)
[ "$before_policies" != NONE ] || fail "2: fixture has no policies; the 'not re-executed' observable would be vacuous"
before_rows=$(q cretas_prod_db "SELECT string_agg(id || ':' || coalesce(factory_id,'-') || ':' || public_approved, ',' ORDER BY id) FROM food_knowledge_documents")
run_runner prod
[ "$rc" = 0 ] || { show; fail "2: prod registration failed rc=$rc"; }
[ "$(ledger cretas_prod_db)" = "$HIST" ] || { show; fail "2: prod ledger is not 3 historical rows: $(ledger cretas_prod_db)"; }
[ "$(policy_oids cretas_prod_db)" = "$before_policies" ] \
    || { show; fail "2: RLS policies were dropped and recreated on prod (legacy SQL was executed again)"; }
if grep -Eq '^(ALTER TABLE|LOCK TABLE|CREATE INDEX|CREATE POLICY|DROP POLICY)' "$tmp/out"; then
    show; fail "2: prod run executed DDL from the legacy files"
fi
[ "$(grep -c '^\[food-kb-migrations\] historical V' "$tmp/out")" = 3 ] || { show; fail "2: expected 3 'historical' report lines"; }
[ "$(q cretas_prod_db "SELECT string_agg(id || ':' || coalesce(factory_id,'-') || ':' || public_approved, ',' ORDER BY id) FROM food_knowledge_documents")" = "$before_rows" ] \
    || fail "2: document rows changed during registration"
for name in "${legacy[@]}"; do
    want=$(sha256sum < "$MIGRATIONS/$name" | cut -d' ' -f1)
    got=$(q cretas_prod_db "SELECT checksum FROM food_kb_migrations WHERE filename='$name'")
    [ "$got" = "$want" ] || fail "2: checksum of $name not recorded correctly"
done
ok "prod applied by hand: 3 historical rows, policy OIDs unchanged, no DDL, checksums recorded"

# =====================================================================
# 3. prod rerun: stable
# =====================================================================
snapshot=$(ledger_full cretas_prod_db)
run_runner prod
[ "$rc" = 0 ] || { show; fail "3: prod rerun failed rc=$rc"; }
[ "$(ledger_full cretas_prod_db)" = "$snapshot" ] || fail "3: ledger changed on rerun"
[ "$(policy_oids cretas_prod_db)" = "$before_policies" ] || fail "3: policies changed on rerun"
if grep -Eq '^\[food-kb-migrations\] (historical|executed) V' "$tmp/out"; then show; fail "3: rerun reported work"; fi
ok "prod rerun: rc=0, ledger and applied_at unchanged, nothing reported"

# =====================================================================
# 4. prod drift after the manual run: refuse
# =====================================================================
drift_case() {   # drift_case <label> <sql> <expected stderr fragment>
    fresh cretas_prod_db
    apply_by_hand cretas_prod_db
    q cretas_prod_db "$2" || fail "4: fixture drift '$1'"
    run_runner prod
    [ "$rc" != 0 ] || { show; fail "4: prod with drift '$1' was registered (rc=0)"; }
    grep -Fq "$3" "$tmp/err" || { show; fail "4: drift '$1' refusal does not say: $3"; }
    [ "$(ledger cretas_prod_db)" = NO_LEDGER ] || fail "4: drift '$1' left a ledger: $(ledger cretas_prod_db)"
    ok "prod drift ($1): rc=$rc, refused, no ledger"
}
drift_case 'policy dropped' 'DROP POLICY tenant_delete ON food_kb_query_log' "postcondition missing: ${legacy[1]}"
drift_case 'FORCE RLS off' 'ALTER TABLE food_kb_feedback NO FORCE ROW LEVEL SECURITY' "postcondition missing: ${legacy[1]}"
drift_case 'index dropped' 'DROP INDEX idx_food_kb_document_factory_id' "postcondition missing: ${legacy[2]}"
drift_case 'default changed' 'ALTER TABLE food_knowledge_documents ALTER COLUMN public_approved SET DEFAULT true' "postcondition missing: ${legacy[2]}"
drift_case 'feedback table missing' 'DROP TABLE food_kb_query_log' 'prerequisite missing in database cretas_prod_db'

# =====================================================================
# 5. test env: legacy files are executed and recorded as executed
# =====================================================================
fresh cretas_db
fresh cretas_prod_db
apply_by_hand cretas_prod_db
run_runner test
[ "$rc" = 0 ] || { show; fail "5: test env run failed rc=$rc"; }
[ "$(ledger cretas_db)" = "$EXEC" ] || { show; fail "5: test ledger is not 3 executed rows: $(ledger cretas_db)"; }
[ "$(structure_ok cretas_db)" = t ] || fail "5: test env structure was not created by the run"
[ "$(q cretas_db 'SELECT public_approved FROM food_knowledge_documents WHERE id=1')" = t ] \
    || fail "5: legacy backfill (public_approved for ownerless rows) did not run on test"
[ "$(ledger cretas_prod_db)" = NO_LEDGER ] || fail "5: --env test touched cretas_prod_db"
snapshot=$(ledger_full cretas_db)
test_policies=$(policy_oids cretas_db)
run_runner test
[ "$rc" = 0 ] || { show; fail "5: test env rerun failed rc=$rc"; }
[ "$(ledger_full cretas_db)" = "$snapshot" ] || fail "5: test ledger changed on rerun"
[ "$(policy_oids cretas_db)" = "$test_policies" ] || fail "5: test env rerun executed the legacy SQL again"
ok "test env: 3 executed rows, structure created, prod untouched, rerun stable"

# =====================================================================
# 6. --env all: test first then prod; a failing test database is reported
#    and prod is not attempted
# =====================================================================
run_runner all
[ "$rc" = 0 ] || { show; fail "6: --env all failed rc=$rc"; }
[ "$(ledger cretas_db)" = "$EXEC" ] || fail "6: test ledger after --env all: $(ledger cretas_db)"
[ "$(ledger cretas_prod_db)" = "$HIST" ] || fail "6: prod ledger after --env all: $(ledger cretas_prod_db)"
[ "$(grep -c '^\[food-kb-migrations\] database=' "$tmp/out")" = 2 ] || { show; fail "6: expected both databases to be visited"; }
ok "--env all: test executed, prod historical"

fresh cretas_db docs no-feedback
fresh cretas_prod_db
apply_by_hand cretas_prod_db
run_runner test
[ "$rc" != 0 ] || { show; fail "6: test env without the feedback tables was accepted"; }
grep -Fq 'prerequisite missing in database cretas_db: tables food_kb_feedback and food_kb_query_log must both exist' "$tmp/err" \
    || { show; fail "6: missing feedback tables on test are not reported clearly"; }
[ "$(ledger cretas_db)" = NO_LEDGER ] || fail "6: failed test run left a ledger"
[ "$(q cretas_db "SELECT count(*) FROM information_schema.columns WHERE table_name='food_knowledge_documents' AND column_name='subcategory'")" = 0 ] \
    || fail "6: failed test run was not rolled back as a whole"
test_rc=$rc
run_runner all
[ "$rc" = "$test_rc" ] || { show; fail "6: --env all rc=$rc differs from --env test rc=$test_rc for the same failure"; }
grep -Fq 'prerequisite missing in database cretas_db' "$tmp/err" || { show; fail "6: --env all does not name the missing tables"; }
grep -Fq 'NOT attempted because cretas_db failed first: cretas_prod_db' "$tmp/err" \
    || { show; fail "6: --env all does not say that prod was not attempted"; }
[ "$(ledger cretas_prod_db)" = NO_LEDGER ] || fail "6: prod was reached although test failed first (order/semantics changed)"
ok "--env all with test missing feedback tables: rc=$rc, named tables, prod reported as not attempted"

# =====================================================================
# 7. new files: executed (also on prod), atomic, no transaction control,
#    checksum pinned
# =====================================================================
mk_dir() { rm -rf -- "$tmp/migs"; mkdir -p "$tmp/migs"; cp "$MIGRATIONS"/V*.sql "$tmp/migs/"; }
mk_dir
printf 'CREATE TABLE food_kb_new_thing(id int);\n' > "$tmp/migs/V20991231_01_new_thing.sql"
fresh cretas_prod_db
apply_by_hand cretas_prod_db
before_policies=$(policy_oids cretas_prod_db)
run_runner prod "$tmp/migs"
[ "$rc" = 0 ] || { show; fail "7: prod run with a new file failed rc=$rc"; }
[ "$(ledger cretas_prod_db)" = "$HIST,executed:V20991231_01_new_thing.sql" ] \
    || fail "7: prod ledger with new file: $(ledger cretas_prod_db)"
[ "$(q cretas_prod_db "SELECT to_regclass('public.food_kb_new_thing') IS NOT NULL")" = t ] || fail "7: new file was not executed on prod"
[ "$(policy_oids cretas_prod_db)" = "$before_policies" ] || fail "7: legacy SQL ran on prod alongside the new file"
ok "new file on prod: executed, legacy still only registered"

printf 'ALTER TABLE food_kb_new_thing ADD COLUMN note text;\n' >> "$tmp/migs/V20991231_01_new_thing.sql"
snapshot=$(ledger_full cretas_prod_db)
run_runner prod "$tmp/migs"
[ "$rc" != 0 ] || { show; fail "7: changed checksum was accepted"; }
grep -Fq 'checksum changed: V20991231_01_new_thing.sql' "$tmp/err" || { show; fail "7: checksum refusal not explicit"; }
[ "$(ledger_full cretas_prod_db)" = "$snapshot" ] || fail "7: ledger changed after checksum refusal"
ok "changed checksum of a recorded file: rc=$rc, refused"

mk_dir
printf 'CREATE TABLE food_kb_first(id int);\n' > "$tmp/migs/V20991231_01_first.sql"
printf 'CREATE TABLE food_kb_second(id int);\nSELECT 1/0;\n' > "$tmp/migs/V20991231_02_broken.sql"
fresh cretas_db
run_runner test "$tmp/migs"
[ "$rc" != 0 ] || { show; fail "7: broken new file was accepted"; }
[ "$(ledger cretas_db)" = NO_LEDGER ] || fail "7: broken run left a ledger: $(ledger cretas_db)"
[ "$(q cretas_db "SELECT to_regclass('public.food_kb_first') IS NULL AND to_regclass('public.food_kb_second') IS NULL
       AND NOT EXISTS (SELECT FROM information_schema.columns WHERE table_name='food_knowledge_documents' AND column_name='subcategory')")" = t ] \
    || fail "7: broken run was not rolled back as a whole"
ok "broken new file: rc=$rc, everything rolled back"

mk_dir
printf 'BEGIN;\nCREATE TABLE food_kb_tx(id int);\nCOMMIT;\n' > "$tmp/migs/V20991231_01_owns_tx.sql"
fresh cretas_db
: > "$SUDO_SHIM_LOG"
run_runner test "$tmp/migs"
[ "$rc" != 0 ] || { show; fail "7: new file with its own BEGIN/COMMIT was accepted"; }
grep -Fq 'must leave transaction control to the runner' "$tmp/err" || { show; fail "7: transaction-control refusal not explicit"; }
[ ! -s "$SUDO_SHIM_LOG" ] || fail "7: psql was reached although the plan was rejected"
[ "$(ledger cretas_db)" = NO_LEDGER ] || fail "7: rejected plan left a ledger"
ok "new file with BEGIN/COMMIT: rejected before reaching the database"

# =====================================================================
# 8. argument contract
# =====================================================================
run_runner staging
[ "$rc" = 2 ] || { show; fail "8: unknown environment rc=$rc, want 2"; }
mkdir -p "$tmp/empty"
run_runner prod "$tmp/empty"
[ "$rc" = 1 ] || { show; fail "8: empty migrations dir rc=$rc, want 1"; }
ok "unknown env rc=2, empty migrations dir rc=1"

echo "READING: CASES_PASSED=$pass"
[ "$pass" = 16 ] || fail "expected 16 passing checks, counted $pass (a case was skipped or added without updating this number)"
echo "PASS: Food KB migration runner ($pass checks on a disposable PostgreSQL)"
