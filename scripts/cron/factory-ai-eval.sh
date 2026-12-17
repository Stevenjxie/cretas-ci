#!/usr/bin/env bash
# Daily Factory READ/WRITE contract evaluation. No tenant or training scope is added.
set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PYDIR="${FACTORY_AI_EVAL_PYDIR:-$ROOT/backend/python}"
ENV_STAGE="${FACTORY_AI_EVAL_ENV_STAGE:-$HOME/.cretas/factory-stage.env}"
ENV_TEST="${FACTORY_AI_EVAL_ENV_TEST:-}"
RECALL_DIR="${FACTORY_AI_EVAL_RECALL_DIR:-}"
LOG="${FACTORY_AI_EVAL_LOG:-$HOME/.cretas/factory-ai-eval.log}"
ALERTS="${FACTORY_AI_EVAL_ALERTS:-$HOME/.cretas/factory-ai-eval-alerts.log}"
readonly BASE=http://127.0.0.1:11010
PYTHON="${FACTORY_AI_EVAL_PYTHON:-python}"

not_measured() {
    local message="FACTORY EVAL NOT-MEASURED rc=2: $1"
    printf '%s\n' "$message" >&2
    printf '%s\n' "$message" >> "$ALERTS" || true
    exit 2
}

mkdir -p "$(dirname "$LOG")" "$(dirname "$ALERTS")" || not_measured 'log directory unavailable'
[ "${FACTORY_AI_EVAL_BASE:-$BASE}" = "$BASE" ] || not_measured 'only local stage is permitted'
[ -d "$PYDIR" ] || not_measured 'Python service directory is unavailable'
command -v "$PYTHON" >/dev/null || not_measured 'Python interpreter is unavailable'
[ -r "$ENV_STAGE" ] || not_measured 'private stage environment is unavailable'
if [ -n "$ENV_TEST" ]; then
    [ -r "$ENV_TEST" ] || not_measured 'private evaluation .env.test is unavailable'
fi
{ : >> "$LOG" && chmod go-rwx -- "$LOG"; } || not_measured 'private response log is unavailable'
cd "$PYDIR" || not_measured 'cannot enter Python service directory'

# Credentials stay in the existing private environment, never in cron arguments/logs.
set -a
source "$ENV_STAGE" >/dev/null 2>&1 || not_measured 'cannot load private stage environment'
if [ -n "$ENV_TEST" ]; then
    source "$ENV_TEST" >/dev/null 2>&1 || not_measured 'cannot load private evaluation .env.test'
fi
set +a

# A ready stage can still point to shared production capacity. Require an
# isolated provider confirmed by the stage owner. Never retry against prod.
[ "${FACTORY_STAGE_ISOLATED_MODEL:-}" = 1 ] || not_measured 'no isolated stage provider confirmed'
export NO_PROXY=127.0.0.1 no_proxy=127.0.0.1
"$PYTHON" -I -c '
import http.client, json
conn = http.client.HTTPConnection("127.0.0.1", 18083, timeout=5)
conn.request("GET", "/health")
r = conn.getresponse()
raise SystemExit(0 if r.status == 200 and json.load(r).get("llmProvidersReady") is True else 2)
' || not_measured 'stage model is not ready'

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

# Refuse redirects from the local stage (including login redirects).
import urllib.request
class StageOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None
urllib.request.install_opener(urllib.request.build_opener(urllib.request.ProxyHandler({}), StageOnly()))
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
