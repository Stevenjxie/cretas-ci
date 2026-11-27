#!/usr/bin/env bash
# Daily Factory READ/WRITE contract evaluation. No tenant or training scope is added.
set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PYDIR="${FACTORY_AI_EVAL_PYDIR:-/www/wwwroot/cretas/code/backend/python}"
ENV_PROD="${FACTORY_AI_EVAL_ENV_PROD:-/www/wwwroot/cretas/.env.prod}"
ENV_TEST="${FACTORY_AI_EVAL_ENV_TEST:-}"
RECALL_DIR="${FACTORY_AI_EVAL_RECALL_DIR:-}"
LOG="${FACTORY_AI_EVAL_LOG:-/www/wwwroot/cretas/logs/factory-ai-eval.log}"
ALERTS="${FACTORY_AI_EVAL_ALERTS:-/www/wwwroot/cretas/logs/factory-ai-eval-alerts.log}"
BASE="${FACTORY_AI_EVAL_BASE:-https://admin.cretaceousfuture.com}"
PYTHON="${FACTORY_AI_EVAL_PYTHON:-$PYDIR/venv-current/bin/python}"

not_measured() {
    local message="FACTORY EVAL NOT-MEASURED rc=2: $1"
    printf '%s\n' "$message" >&2
    printf '%s\n' "$message" >> "$ALERTS" || true
    exit 2
}

[ -d "$PYDIR" ] || not_measured 'Python service directory is unavailable'
[ -x "$PYTHON" ] || not_measured 'service venv-current interpreter is unavailable'
[ -r "$ENV_PROD" ] || not_measured 'production evaluation environment is unavailable'
if [ -n "$ENV_TEST" ]; then
    [ -r "$ENV_TEST" ] || not_measured 'private evaluation .env.test is unavailable'
fi
{ : >> "$LOG" && chmod go-rwx -- "$LOG"; } || not_measured 'private response log is unavailable'
cd "$PYDIR" || not_measured 'cannot enter Python service directory'

# Credentials stay in the existing private environment, never in cron arguments/logs.
set -a
source "$ENV_PROD" >/dev/null 2>&1 || not_measured 'cannot load production evaluation environment'
if [ -n "$ENV_TEST" ]; then
    source "$ENV_TEST" >/dev/null 2>&1 || not_measured 'cannot load private evaluation .env.test'
fi
set +a

{
    overall=0
    for battery in READ WRITE; do
        case "$battery" in
            READ) module=smartbi.scripts.factory_ai_eval ;;
            WRITE) module=smartbi.scripts.factory_write_eval ;;
        esac
        printf '=== %s factory %s eval ===\n' "$(date '+%F %T')" "$battery"
        # Only a battery that returned its verdict can produce exit 10 internally.
        # Raw interpreter exit 1 (e.g. a broken import) is an instrument failure.
        if PYTHONIOENCODING=utf-8 "$PYTHON" -X utf8 -c '
from importlib import import_module
import sys

module = sys.argv.pop(1)
result = import_module(module).main()
sys.exit({0: 0, 1: 10, 2: 2}[result] if type(result) is int and result in (0, 1, 2) else 2)
' "$module" --base "$BASE"; then
            result=0
        else
            result=$?
        fi
        case "$result" in
            0) ;;
            10)
                result=1
                printf 'FACTORY %s EVAL FAILED rc=1\n' "$battery" >> "$ALERTS" \
                    || not_measured 'cannot append evaluation alert'
                [ "$overall" -ne 0 ] || overall=1
                ;;
            *)
                printf 'FACTORY %s EVAL NOT-MEASURED rc=2 (process rc=%s)\n' "$battery" "$result" >> "$ALERTS" \
                    || not_measured 'cannot append evaluation alert'
                result=2
                overall=2
                ;;
        esac
        printf '=== factory %s done (rc=%s) ===\n' "$battery" "$result"
    done
    # The private sealed run and retrieval evidence are supplied only on the local evaluator.
    if [ -n "$RECALL_DIR" ]; then
        if "$PYTHON" -X utf8 "$ROOT/tests/semantic-read/candidate_recall.py" \
            --run "$RECALL_DIR/turns.jsonl" --snapshot "$RECALL_DIR/retrieval-snapshot.json" \
            --catalog "$RECALL_DIR/f006-catalog.json" --sealed "$RECALL_DIR/sealed" \
            --output "$RECALL_DIR/candidate-recall.json"; then
            printf '=== factory RECALL done (rc=0) ===\n'
        else
            printf 'FACTORY RECALL EVAL NOT-MEASURED rc=2\n' >> "$ALERTS" \
                || not_measured 'cannot append candidate recall alert'
            printf '=== factory RECALL done (rc=2) ===\n'
            overall=2
        fi
    fi
    exit "$overall"
} >> "$LOG" 2>&1
