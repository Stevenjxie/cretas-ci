#!/usr/bin/env bash
# Isolated executable contract: never reads credentials or calls a real evaluator.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TASK_TMP="$(mktemp -d)"
trap 'rm -rf -- "$TASK_TMP"' EXIT
mkdir -p "$TASK_TMP/py/venv-current/bin" "$TASK_TMP/py/smartbi/scripts"
cat > "$TASK_TMP/py/smartbi/scripts/factory_ai_eval.py" <<'PY'
import os

result = os.environ["FACTORY_TEST_RESULT"]
if result == "crash":
    raise ImportError("fixture module crash")

def main():
    if result == "raw-7":
        raise SystemExit(7)
    return int(result)
PY
cp "$TASK_TMP/py/smartbi/scripts/factory_ai_eval.py" "$TASK_TMP/py/smartbi/scripts/factory_write_eval.py"
cat > "$TASK_TMP/py/venv-current/bin/python" <<'FAKE'
#!/usr/bin/env bash
set -eu
if [ "$1" = -I ]; then exit "${STAGE_HEALTH_RC:-0}"; fi
case "${5:-}" in
    smartbi.scripts.factory_ai_eval) export FACTORY_TEST_RESULT="${FACTORY_TEST_READ_RC:-0}" ;;
    smartbi.scripts.factory_write_eval) export FACTORY_TEST_RESULT="${FACTORY_TEST_WRITE_RC:-0}" ;;
    *)
        case "${3:-}" in */candidate_recall.py) exec python "$@" ;; esac
        exit 91
        ;;
esac
printf '%s\n' "$5 $6 $7" >> "$FACTORY_TEST_CALLS"
exec python "$@"
FAKE
chmod +x "$TASK_TMP/py/venv-current/bin/python"
printf 'export FACTORY_EVAL_USERNAME=fixture_only\n' > "$TASK_TMP/production.env"
export FACTORY_AI_EVAL_PYDIR="$TASK_TMP/py"
export FACTORY_AI_EVAL_ENV_STAGE="$TASK_TMP/production.env"
export FACTORY_AI_EVAL_PYTHON="$TASK_TMP/py/venv-current/bin/python"
export FACTORY_STAGE_ISOLATED_MODEL=1
export FACTORY_AI_EVAL_LOG="$TASK_TMP/eval.log"
export FACTORY_AI_EVAL_ALERTS="$TASK_TMP/alerts.log"
unset FACTORY_AI_EVAL_BASE
export FACTORY_TEST_CALLS="$TASK_TMP/calls.log"

run_case() {
    local read_rc=$1 write_rc=$2 expected=$3 actual
    : > "$FACTORY_TEST_CALLS"
    : > "$FACTORY_AI_EVAL_ALERTS"
    export FACTORY_TEST_READ_RC=$read_rc FACTORY_TEST_WRITE_RC=$write_rc
    if bash "$ROOT/scripts/cron/factory-ai-eval.sh"; then actual=0; else actual=$?; fi
    [ "$actual" -eq "$expected" ] || { echo "wrong aggregate status: $actual" >&2; exit 1; }
    [ "$(wc -l < "$FACTORY_TEST_CALLS" | tr -d ' ')" -eq 2 ]
    grep -qx 'smartbi.scripts.factory_ai_eval --base http://127.0.0.1:11010' "$FACTORY_TEST_CALLS"
    grep -qx 'smartbi.scripts.factory_write_eval --base http://127.0.0.1:11010' "$FACTORY_TEST_CALLS"
}

run_case 0 0 0
[ ! -s "$FACTORY_AI_EVAL_ALERTS" ]
run_case 1 0 1
grep -q 'READ EVAL FAILED' "$FACTORY_AI_EVAL_ALERTS"
run_case 0 2 2
grep -q 'WRITE EVAL NOT-MEASURED' "$FACTORY_AI_EVAL_ALERTS"
run_case 2 1 2
grep -q 'READ EVAL NOT-MEASURED' "$FACTORY_AI_EVAL_ALERTS"
grep -q 'WRITE EVAL FAILED' "$FACTORY_AI_EVAL_ALERTS"
run_case raw-7 0 2
grep -q 'READ EVAL NOT-MEASURED rc=2 (process rc=7)' "$FACTORY_AI_EVAL_ALERTS"
run_case crash 0 2
grep -q 'ImportError: fixture module crash' "$FACTORY_AI_EVAL_LOG"
grep -q 'READ EVAL NOT-MEASURED rc=2 (process rc=1)' "$FACTORY_AI_EVAL_ALERTS"
if grep -q 'READ EVAL FAILED' "$FACTORY_AI_EVAL_ALERTS"; then exit 1; fi
if ALERT_SINK=stdout ALERT_DIGEST_LOGS_DIR="$TASK_TMP" ALERT_DIGEST_STATE_DIR="$TASK_TMP/digest" \
    bash "$ROOT/scripts/cron/alert-digest.sh" > "$TASK_TMP/delivery.log"; then
    exit 1
else
    [ "$?" -eq 1 ]
fi
grep -q 'READ EVAL NOT-MEASURED' "$TASK_TMP/delivery.log"
echo 'Injected ImportError: cron rc=2, NOT-MEASURED reached stdout digest'

export FACTORY_AI_EVAL_RECALL_DIR="$TASK_TMP/recall"
mkdir -p "$FACTORY_AI_EVAL_RECALL_DIR/sealed"
printf '%s\n' '{"dialogues":[{"id":"a","turns":[{"turn":1,"intent":"EQUIPMENT_LIST","input":"设备"}]}]}' \
    > "$FACTORY_AI_EVAL_RECALL_DIR/sealed/A_multiturn.json"
printf '%s\n' '{"id":"b","intent":"EQUIPMENT_LIST","utterance":"设备"}' \
    > "$FACTORY_AI_EVAL_RECALL_DIR/sealed/B_decision.jsonl"
printf '%s\n' '{"set":"A","id":"a","turn":1,"candidates":["EQUIPMENT_LIST"],"outcome":"EXECUTE","intent":"EQUIPMENT_LIST"}' \
    '{"set":"B","id":"b","turn":1,"candidates":[],"outcome":"NONE"}' > "$FACTORY_AI_EVAL_RECALL_DIR/turns.jsonl"
printf '%s\n' '{"results":{"设备":{"blend":[["EQUIPMENT_LIST",0.9]]}}}' > "$FACTORY_AI_EVAL_RECALL_DIR/retrieval-snapshot.json"
printf '%s\n' '[{"intentCode":"EQUIPMENT_LIST","isActive":true}]' > "$FACTORY_AI_EVAL_RECALL_DIR/f006-catalog.json"
run_case 0 0 0
grep -q 'factory RECALL done (rc=0)' "$FACTORY_AI_EVAL_LOG"
python -X utf8 -c '
import json, sys
from pathlib import Path

report = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
for group, actual_hits in (("A", 1), ("B", 0)):
    recall = report[group]["recall"]
    assert set(recall) == {"actual", "k5", "k10", "k20"}
    assert all(reading["n"] == 1 for reading in recall.values())
    assert recall["actual"]["ok"] == actual_hits
    assert all(recall[k]["ok"] == 1 for k in ("k5", "k10", "k20"))
' "$FACTORY_AI_EVAL_RECALL_DIR/candidate-recall.json"
: > "$FACTORY_AI_EVAL_RECALL_DIR/turns.jsonl"
run_case 0 0 2
grep -q 'FACTORY RECALL EVAL NOT-MEASURED rc=2' "$FACTORY_AI_EVAL_ALERTS"
grep -q 'candidate recall has a zero denominator' "$FACTORY_AI_EVAL_LOG"
unset FACTORY_AI_EVAL_RECALL_DIR

: > "$FACTORY_TEST_CALLS"
for setting in FACTORY_AI_EVAL_BASE=https://admin.cretaceousfuture.com FACTORY_STAGE_ISOLATED_MODEL=0 STAGE_HEALTH_RC=2; do
    if env "$setting" bash "$ROOT/scripts/cron/factory-ai-eval.sh"; then exit 1; else [ "$?" -eq 2 ]; fi
    [ ! -s "$FACTORY_TEST_CALLS" ]
done
export FACTORY_AI_EVAL_ENV_STAGE="$TASK_TMP/missing.env"
if bash "$ROOT/scripts/cron/factory-ai-eval.sh"; then exit 1; else [ "$?" -eq 2 ]; fi
[ ! -s "$FACTORY_TEST_CALLS" ]
export FACTORY_AI_EVAL_ENV_STAGE="$TASK_TMP/production.env"
export FACTORY_AI_EVAL_PYTHON="$TASK_TMP/no-venv/bin/python"
mkdir -p "$TASK_TMP/no-venv"
export FACTORY_AI_EVAL_PYDIR="$TASK_TMP/no-venv"
if bash "$ROOT/scripts/cron/factory-ai-eval.sh"; then exit 1; else [ "$?" -eq 2 ]; fi
[ ! -s "$FACTORY_TEST_CALLS" ]
export FACTORY_AI_EVAL_PYDIR="$TASK_TMP/missing-python"
if bash "$ROOT/scripts/cron/factory-ai-eval.sh"; then exit 1; else [ "$?" -eq 2 ]; fi
[ ! -s "$FACTORY_TEST_CALLS" ]
echo 'Factory evaluation cron: 11 executable cases and 3 stage guard cases passed'
