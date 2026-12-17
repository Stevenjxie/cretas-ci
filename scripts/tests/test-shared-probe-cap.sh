#!/usr/bin/env bash
# GUARDS=scripts/cron/cron-common.sh,scripts/cron/probe-llm-registry.sh,scripts/deploy/llm-router-billing-canary.sh
set -eu
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export PROBE_STATE_DIR="$tmp" PROBE_LLM_LOG="$tmp/log" PROBE_LLM_ENV_FILE="$tmp/env"
export CRON_PROC_ROOT="$tmp" CRON_BIN_PATH="$tmp:/usr/bin:/bin"
mkdir -p "$tmp"/{scripts,common,venv-current/bin,123}
touch "$tmp/env" "$tmp/venv-current/bin/activate" "$tmp/common/__init__.py"
cp backend/python/scripts/probe_llm_registry.py "$tmp/scripts/"
cp backend/python/common/llm_probe.py "$tmp/common/"
cp backend/python/aliyun_switch.py "$tmp/"
ln -s /usr/bin/python3 "$tmp/python"
printf '#!/bin/sh\necho 123\n' > "$tmp/systemctl"
chmod +x "$tmp/systemctl"
printf 'LLM_ALIYUN_A_API_KEY=fixture\0' > "$tmp/123/environ"
cat > "$tmp/common/llm_router.py" <<'PY'
import datetime, enum
from contextvars import ContextVar
SLOT = enum.Enum("SLOT", "DECISION REVIEW")
_TEXT_TAIL = _NO_TEXT_TAIL_SLOTS = []
_SLOT_PARAMS = {}
_CHOICE_PAIR = ContextVar("pair")
ALIYUN_B_DECISION_PAIR = ("aliyun_b_vl", "decision-model")
def is_paid_denied(model): return model.startswith("qwen3.8-flash")
_today = datetime.date.today
_REGISTRY_AUDIT_DATE = _today()
_REGISTRY_MAX_AGE_DAYS = 21
_ALIYUN_FREE_QUOTA = {("aliyun_" + a + "_vl", "glm-5.4"): None for a in "acb"}
_ALIYUN_FREE_QUOTA.update({("aliyun_b_vl", m): None for m in ("m1","m2","m3","expired","qwen3.8-flash")})
def _refuse_reason(a,m): return "expired" if m == "expired" else None
def _slot_refuse_reason(s,a,m):
    assert _CHOICE_PAIR.get() == (a,m)
    return _refuse_reason(a,m)
def _provider_config(a): return "https://" + a + ".invalid", "fixture"
def _auth_headers(a,k): return {}
def _is_quota_exhausted(*args): return False
def _normalize_payload_for_provider(p,a): return p
def _apply_slot_params(*args): return {"enable_thinking": False}
PY
cat > "$tmp/httpx.py" <<'PY'
import os
class Client:
    def __init__(self, **kw): pass
    def __enter__(self): return self
    def __exit__(self,*args): pass
    def post(self,url,json,**kw):
        with open("calls","a") as f:
            print(url,json["model"],json.get("max_tokens"),"enable_thinking" in json,file=f)
        if os.getenv("fail"): raise ConnectionError()
        self.status_code = int(os.getenv("status","200"))
        self.text = '{"choices":[{"message":{"content":"ok"}}]}' if self.status_code == 200 else '{"error":{"code":"invalid_parameter_error"}}'
        return self
class AsyncClient(Client):
    async def __aenter__(self): return self
    async def __aexit__(self,*args): pass
    async def post(self,*args,**kw): return super().post(*args,**kw)
PY
export PROBE_LLM_ALERTS="$tmp/alerts" LLM_ROUTER_ALERTS="$tmp/alerts"
export LLM_ALIYUN_ENABLED=1 PROBE_LLM_PYDIR="$tmp" LLM_ROUTER_PYDIR="$tmp"
date() {
    if [[ "$1" == +%H%M ]]; then
        [[ "$TZ" == Asia/Shanghai ]] || return 1
        echo "$clock"
    else
        command date "$@"
    fi
}
export -f date
for script in scripts/cron/probe-llm-registry.sh scripts/deploy/llm-router-billing-canary.sh; do
    for clock in 0629 0930 2359; do
        export clock
        : > "$tmp/alerts"
        if bash "$script" --scheduled; then exit 1; else test "$?" = 2; fi
        grep -q 'reason=outside-window' "$tmp/alerts"
        grep -q 'NOT-MEASURED rc=2' "$tmp/alerts"
    done
    if [[ "$script" == *billing* ]]; then n=5; else n=6; fi
    for clock in 0630 0700 0929; do
        export clock
        mkdir "$tmp/$n-$clock"
        export PROBE_STATE_DIR="$tmp/$n-$clock"
        : > "$tmp/calls"
        bash "$script" --scheduled
        test "$(sort -u "$tmp/calls" | grep -c ' 16 False$')" = "$n"
        ! grep -Eq 'expired|qwen3.8-flash' "$tmp/calls" || exit 1
        : > "$tmp/alerts"
        if bash "$script" --scheduled; then exit 1; else test "$?" = 2; fi
        grep -q "requests=$n daily_cap=$n" "$tmp/alerts"
        test "$(wc -l < "$tmp/calls")" = "$n"
    done
    export PROBE_STATE_DIR="$tmp"
    : > "$tmp/calls"
    if fail=1 bash "$script" --scheduled; then exit 1; else rc=$?; fi
    test "$rc" = 1 || test "$rc" = 2
    test "$(wc -l < "$tmp/calls")" = "$n"
done
grep -q 'aliyun_c_vl/glm-5.4 HTTP=200 error_code=-' "$tmp/log"
mkdir "$tmp/errors"
export PROBE_STATE_DIR="$tmp/errors"
if status=400 bash scripts/cron/probe-llm-registry.sh --scheduled; then exit 1; else test "$?" = 1; fi
test "$(grep -c 'HTTP=400 error_code=invalid_parameter_error' "$tmp/log")" = 6
. scripts/cron/cron-common.sh
cron_shared_probe_limit "$tmp/alerts" test
cron_probe_reserve billing 5 same & a=$!
cron_probe_reserve billing 5 same & b=$!
ra=0; rb=0
wait "$a" || ra=$?
wait "$b" || rb=$?
[[ "$ra,$rb" == 0,2 || "$ra,$rb" == 2,0 ]]
echo 'PASS 12 boundaries, N/N+1, payload, no retries, audit codes, concurrent duplicate'
