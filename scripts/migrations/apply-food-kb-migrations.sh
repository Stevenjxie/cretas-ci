#!/usr/bin/env bash
# Food KB migration runner (cretas_db / cretas_prod_db). Tested end to end by
# scripts/tests/test-food-kb-migration-runner.sh on a disposable PostgreSQL.
#
# Authoring rules for new V*.sql files:
#   - Every pending file of one database runs in ONE transaction owned by this
#     runner: no BEGIN/COMMIT in the file, and no CREATE INDEX CONCURRENTLY.
#   - Files are fed to psql stdin, so psql variable syntax is live: the text
#     `:pending` (or any `:name` matching a psql variable) is substituted.
#   - `--env all` runs cretas_db first and stops at the first failing database;
#     later databases are then NOT attempted (reported on stderr).
set -euo pipefail
export LC_ALL=C

if [[ $# != 3 ]]; then
    echo 'Usage: apply-food-kb-migrations.sh --env <test|prod|all> MIGRATIONS_DIR' >&2
    exit 2
fi
[[ "$1" == --env && -d "$3" ]] || exit 2
case "$2" in
    test) databases=(cretas_db) ;;
    prod) databases=(cretas_prod_db) ;;
    all) databases=(cretas_db cretas_prod_db) ;;
    *) echo "Unknown environment: $2" >&2; exit 2 ;;
esac

shopt -s nullglob
files=("$3"/V*.sql)
if [[ ${#files[@]} == 0 ]]; then
    echo 'No Food KB migrations found' >&2
    exit 1
fi

# These three files had been applied manually to prod (B582). Always run
# catalog checks before recording their historical state in the new ledger.
historical_postcondition() {
    case "$1" in
        V20260429_01_add_subcategory.sql)
            cat <<'SQL'
    EXISTS (SELECT FROM information_schema.columns WHERE table_schema='public'
            AND table_name='food_knowledge_documents' AND column_name='subcategory'
            AND data_type='character varying')
    AND to_regclass('public.idx_food_kb_category_subcategory') IS NOT NULL
    AND to_regclass('public.idx_food_kb_subcategory') IS NOT NULL
SQL
            ;;
        V20260825_01_food_kb_feedback_tenant_isolation.sql)
            cat <<'SQL'
    (SELECT count(*) FROM information_schema.columns WHERE table_schema='public'
     AND table_name IN ('food_kb_feedback', 'food_kb_query_log') AND column_name='factory_id'
     AND data_type='character varying' AND character_maximum_length=64)=2
    AND (SELECT count(*) FROM pg_class WHERE oid IN
         (to_regclass('public.food_kb_feedback'), to_regclass('public.food_kb_query_log'))
         AND relrowsecurity AND relforcerowsecurity)=2
    AND (SELECT count(*) FROM pg_policies WHERE schemaname='public'
         AND tablename IN ('food_kb_feedback', 'food_kb_query_log')
         AND (policyname, cmd) IN (('tenant_select','SELECT'), ('tenant_insert','INSERT'),
                                  ('tenant_update','UPDATE'), ('tenant_delete','DELETE')))=8
    AND to_regclass('public.idx_food_kb_feedback_factory_created') IS NOT NULL
    AND to_regclass('public.idx_food_kb_feedback_factory_session') IS NOT NULL
    AND to_regclass('public.idx_food_kb_query_log_factory_session_created') IS NOT NULL
SQL
            ;;
        V20261130_01_food_kb_document_owner.sql)
            cat <<'SQL'
    EXISTS (SELECT FROM information_schema.columns WHERE table_schema='public'
            AND table_name='food_knowledge_documents' AND column_name='factory_id'
            AND data_type='character varying' AND character_maximum_length=64)
    AND EXISTS (SELECT FROM information_schema.columns WHERE table_schema='public'
                AND table_name='food_knowledge_documents' AND column_name='public_approved'
                AND data_type='boolean' AND is_nullable='NO' AND column_default='false')
    AND to_regclass('public.idx_food_kb_document_factory_id') IS NOT NULL
SQL
            ;;
    esac
}

# V20260825_01 skips itself when the two feedback tables do not exist (their
# CREATE TABLE is not in this repo). The postcondition could then never hold,
# so say which tables are missing instead of a bare "postcondition missing".
historical_prerequisite() {
    case "$1" in
        V20260825_01_food_kb_feedback_tenant_isolation.sql)
            cat <<'SQL'
DO $$
BEGIN
    IF to_regclass('public.food_kb_feedback') IS NULL
       OR to_regclass('public.food_kb_query_log') IS NULL THEN
        RAISE EXCEPTION 'Food KB migration prerequisite missing in database %: tables food_kb_feedback and food_kb_query_log must both exist before V20260825_01_food_kb_feedback_tenant_isolation.sql can be recorded (their CREATE TABLE is not in this repo; create them first). Nothing was recorded.', current_database();
    END IF;
END
$$;
SQL
            ;;
    esac
}

plan="$(mktemp)"
trap 'rm -f -- "$plan"' EXIT

write_plan() {
    local db="$1" file name checksum postcondition method
    cat <<'SQL'
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL search_path TO public;
SELECT pg_advisory_xact_lock(453083755392291437);
CREATE TABLE IF NOT EXISTS public.food_kb_migrations (
    filename text PRIMARY KEY,
    checksum text NOT NULL,
    applied_at timestamptz NOT NULL DEFAULT now(),
    method text NOT NULL CHECK (method IN ('executed', 'historical'))
);
SQL
    for file in "${files[@]}"; do
        name="${file##*/}"
        if [[ ! "$name" =~ ^V[0-9]{8}_[0-9]{2}_[A-Za-z0-9_]+\.sql$ ]]; then
            echo "Invalid Food KB migration filename: $name" >&2
            return 1
        fi
        checksum="$(sha256sum < "$file" | cut -d' ' -f1)" || return
        postcondition="$(historical_postcondition "$name")" || return
        cat <<SQL
DO \$\$
BEGIN
    IF EXISTS (SELECT FROM public.food_kb_migrations WHERE filename='$name' AND checksum<>'$checksum') THEN
        RAISE EXCEPTION 'Food KB migration checksum changed: $name';
    END IF;
END
\$\$;
SELECT NOT EXISTS (SELECT FROM public.food_kb_migrations WHERE filename='$name') AS pending \gset
\if :pending
SQL
        method=executed
        if [[ -n "$postcondition" && "$db" == cretas_prod_db ]]; then
            method=historical
        elif [[ -n "$postcondition" ]]; then
            # Legacy files contain outer BEGIN/COMMIT. The runner owns the
            # transaction so DDL and the ledger entry commit together.
            sed -E '/^[[:space:]]*(BEGIN|COMMIT);[[:space:]]*$/d' "$file" || return
        else
            if grep -Eiq '^[[:space:]]*(BEGIN|START TRANSACTION|COMMIT|ROLLBACK)([[:space:]]+WORK)?[[:space:]]*;' "$file"; then
                echo "Food KB migration must leave transaction control to the runner: $name" >&2
                return 1
            fi
            cat "$file" || return
        fi
        if [[ -n "$postcondition" ]]; then
            historical_prerequisite "$name" || return
            cat <<SQL
DO \$\$
BEGIN
    IF NOT ($postcondition) THEN
        RAISE EXCEPTION 'Food KB migration postcondition missing: $name';
    END IF;
END
\$\$;
SQL
        fi
        printf "\nINSERT INTO public.food_kb_migrations (filename, checksum, method) VALUES ('%s', '%s', '%s');\n" \
            "$name" "$checksum" "$method"
        printf '\\echo [food-kb-migrations] %s %s\n\\endif\n' "$method" "$name"
    done
    printf 'COMMIT;\n'
}

for index in "${!databases[@]}"; do
    db="${databases[$index]}"
    write_plan "$db" > "$plan"
    echo "[food-kb-migrations] database=$db"
    status=0
    sudo -u postgres psql -X -v ON_ERROR_STOP=1 -d "$db" < "$plan" || status=$?
    if [[ "$status" != 0 ]]; then
        # Same order and exit code as before; only make the outcome explicit.
        echo "[food-kb-migrations] FAILED database=$db rc=$status: transaction rolled back, nothing recorded for $db" >&2
        remaining=("${databases[@]:$((index + 1))}")
        if [[ ${#remaining[@]} != 0 ]]; then
            echo "[food-kb-migrations] NOT attempted because $db failed first: ${remaining[*]}" >&2
        fi
        exit "$status"
    fi
done
