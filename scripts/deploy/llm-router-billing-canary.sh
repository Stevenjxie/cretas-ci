#!/usr/bin/env bash
if [[ "${LLM_ALIYUN_ENABLED:-}" != 1 && "${LLM_ALIYUN_DECISION_ENABLED:-}" == 0 ]]; then
    echo "DISABLED: aliyun off by decision 2026-12-12"
    exit 0
fi

# ─────────────────────────────────────────────────────────────────────────────
# LLM router billing-safety CANARY  (spec 2026-07-01-smart-llm-router-spec.md)
#
# The router only calls `已开启`(ON) models, which 403 on exhaustion and never bill.
# But the ON toggle lives in the Aliyun console and can be flipped OFF by anyone, or a
# model can be retired (404 NOSKU) — the static allowlist can't see either.
# This canary probes the active Aliyun free-quota pairs with a synthetic one-token
# request. It also warns when the registry snapshot is stale (>21d → re-audit console).
#
# Runs ON server 47 (has the keys + venv + deployed module). Exit 1 on any flag so a
# cron wrapper can alert. Intended cadence: weekly  (crontab example at bottom).
#
# Manual run:  bash /www/wwwroot/cretas/code/scripts/deploy/llm-router-billing-canary.sh
# ─────────────────────────────────────────────────────────────────────────────
set -uo pipefail
PYDIR="${LLM_ROUTER_PYDIR:-/www/wwwroot/cretas/code/backend/python}"
ALERTS="${LLM_ROUTER_ALERTS:-/www/wwwroot/cretas/logs/llm-canary-alerts.log}"
# 🔴 2026-09-06 审计: 原来 `source venv38/bin/activate` —— venv38 早已不在(现在只有
#    venv311 与 venv-current 链接), `set -u` 无 `-e` 下 source 失败**不中止**, 掉回系统
#    python 3.6.8, `from __future__ import annotations` SyntaxError。实测从 2026-08-03 起
#    每周崩一次(日志里 5 个 SyntaxError), 而 crontab 那行 `|| echo "LLM canary FLAGGED"`
#    把崩溃写成了账单告警。⇒ venv 用 venv-current, 不在就 rc=2 说清楚; 三态措辞由本脚本
#    自己写进 $ALERTS, crontab 那个 `|| echo` 应当去掉(见审计文档)。
# ⛔ source 失败必须停: `set -uo pipefail` 无 -e, 不守的话五个 cron_* 逐个 command not found,
#    heredoc 落到 cron 默认 PATH 的 python 3.6.8 ⇒ SyntaxError ⇒ rc=1 ⇒ 写成「FLAGGED rc=1」
#    (终审实测复现)。47 上 cron-common.sh 随 3d 同步、本脚本走 installer, 装序错一次就是这条路。
# shellcheck source=scripts/cron/cron-common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../cron/cron-common.sh" || {
    echo "LLM CANARY INSTRUMENT DEAD $(date '+%F %T') reason=cron-common-missing — scripts/cron/cron-common.sh 没装 (装序: 先 cron/ 再本脚本), 本次读数作废" >> "$ALERTS"
    echo "LLM CANARY INSTRUMENT DEAD reason=cron-common-missing" >&2; exit 2; }
cron_pin_path
if [[ "${1:-}" == --scheduled || "$PYDIR" == /www/wwwroot/cretas/code/backend/python && $# == 0 ]]; then
    cron_shared_probe_limit "$ALERTS" "LLM CANARY" || exit 2
fi
cron_require_cmds "$ALERTS" "LLM CANARY" systemctl grep date
cd "$PYDIR" || cron_dead "$ALERTS" "LLM CANARY" "pydir-missing" "no $PYDIR"
cron_activate_venv "$PYDIR/venv-current/bin/activate" "$ALERTS" "LLM CANARY"
# llm_router.py 用 `from __future__ import annotations`(3.7+); 系统 python 是 3.6.8。
python -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 7) else 1)' \
    || cron_dead "$ALERTS" "LLM CANARY" "python-too-old" "$(command -v python): $(python --version 2>&1)"
# 🔴 密钥源 (2026-09-06 终审实测): 原来 `eval "$(systemctl show cretas-python -p Environment …)"` ——
#    那只列 unit 里 inline 的 Environment=, 而密钥自 07-20 起在 EnvironmentFile=.env.prod ⇒ 这里
#    7 周一直是空密钥, canary 每行 NO-KEY、`0 billing-safe`, 而 rc=1 又被 crontab 记成账单告警。
#    venv 修好 ≠ 修好: 密钥读不到, 探针照样一个字都量不到。⇒ 问活进程要 (形态 A′)。
cron_export_service_env cretas-python "$ALERTS" "LLM CANARY" '^LLM_ALIYUN_[ABC]_(API_KEY|BASE_URL)$'
n_keys=0
for v in LLM_ALIYUN_A_API_KEY LLM_ALIYUN_B_API_KEY LLM_ALIYUN_C_API_KEY; do
    [ -n "${!v:-}" ] && n_keys=$((n_keys + 1))
done
[ "$n_keys" -gt 0 ] || cron_dead "$ALERTS" "LLM CANARY" "no-llm-keys-in-service-environ" \
    "cretas-python 没有配置非空的阿里云 API key，探针无法读数"

out=$(python - <<'PY'
import sys, os, datetime, traceback
# 🔴 未捕获异常 ⇒ INSTRUMENT DEAD + exit 2, ⛔ 不是 python 默认的 rc=1 —— 2026-09-06 首跑
#    `KeyError: 'aistore'` 就是以 rc=1 落进 wrapper 的「FLAGGED rc=1」(又一条假账单告警)。
def _dead_hook(t, v, tb):
    traceback.print_exception(t, v, tb)
    print(f"INSTRUMENT DEAD: unhandled {t.__name__}: {v}")
    sys.stdout.flush(); sys.stderr.flush()
    os._exit(2)
sys.excepthook = _dead_hook
import httpx
# The router imports the deployed common.llm_client; a stub here shadows its
# EgressRedactionError and prevents the instrument from starting.
import common.llm_router as r

from common.llm_probe import decision_pairs
from aliyun_switch import aliyun_enabled

pairs = ([pair for pair in r._ALIYUN_FREE_QUOTA if r._refuse_reason(*pair) is None]
         if aliyun_enabled() else decision_pairs(r._ALIYUN_FREE_QUOTA))
# 🔴 端点/密钥**只**从 router 自己的 _provider_config 取 (形态 D): 原来这里抄了一份 5 账号的
#    CFG 表, 注册表换成 aistore/deepseek/zhipu 之后 `CFG[account]` 当场 KeyError。
#    _provider_config 对未知账号返回 ("", "") —— base 空 = UNKNOWN-PROVIDER, key 空 = NO-KEY,
#    两者要分开: 前者是注册表/路由不一致(要人看), 后者是密钥没配。
def _classify(sc, body):
    """None = billing-safe (200 has-quota / 403 FreeTierOnly / 402 free-exhausted);
    else a flag string. 404 NOSKU = retired; other = toggle flip / possible bill."""
    if 200 <= sc < 300:
        return None
    if sc in (402, 403) and r._is_quota_exhausted(sc, body):
        return None
    return f"HTTP {sc}"

flags, safe = [], 0
with httpx.Client(timeout=30.0) as cli:
    for account, model in pairs:
        base, key = r._provider_config(account)
        if not base:
            flags.append(f"{account}/{model}: UNKNOWN-PROVIDER({account} not in _provider_config)"); continue
        if not key:
            flags.append(f"{account}/{model}: NO-KEY(LLM_{account.upper()}_API_KEY)"); continue
        payload = {"model": model, "messages": [{"role": "user", "content": "hi"}],
                   "max_tokens": 1, "enable_thinking": False}
        hdr = {"Authorization": f"Bearer {key}"}
        result = "ERR unknown"
        # Retry once on transient timeout/network error so a blip doesn't cry wolf —
        # only a PERSISTENT bad status (real toggle flip / retired model) should flag.
        for attempt in (1, 2):
            try:
                resp = cli.post(f"{base}/chat/completions", headers=hdr, json=payload)
                result = _classify(resp.status_code, resp.text)
                break                                      # got a real HTTP status → trust it
            except Exception as e:
                result = f"ERR {type(e).__name__} (x{attempt})"
                # transient (timeout/connection) → retry once; a 2nd failure flags
        if result is None:
            safe += 1
        else:
            flags.append(f"{account}/{model}: {result}")

age = (datetime.date.today() - r._REGISTRY_AUDIT_DATE).days
print(f"[canary {datetime.date.today()}] {len(pairs)} entries · {safe} billing-safe · "
      f"registry age {age}d (audit {r._REGISTRY_AUDIT_DATE})")
# 仪器死 ≠ 账单告警: 每一条都 NO-KEY 说明探针根本没发出过一个请求 (07-20 ~ 08-31 实测就是这样),
# 那是 rc=2「没量到」, ⛔ 不是 rc=1「有条目非 billing-safe」。
no_key = sum(1 for f in flags if ": NO-KEY(" in f)
if not pairs:
    print("INSTRUMENT DEAD: no active Aliyun free-quota entries")
    sys.exit(2)
if pairs and no_key == len(pairs):
    print(f"INSTRUMENT DEAD: {no_key}/{len(pairs)} entries NO-KEY — no probe was sent; keys not loaded")
    sys.exit(2)
rc = 0
if age > r._REGISTRY_MAX_AGE_DAYS:
    print(f"⚠️  REGISTRY STALE ({age}d > {r._REGISTRY_MAX_AGE_DAYS}d) — re-scrape console + refresh _SAFE_MODELS")
    rc = 3
if flags:
    print(f"⚠️  {len(flags)} FLAGGED (toggle flip / retired / possible bill — investigate):")
    for f in flags:
        print("   " + f)
    rc = 1
if rc == 0:
    print("✅ canary PASS — every registry entry still billing-safe, registry fresh")
print("👉 also eyeball the Aliyun 账单 (DashScope/百炼) — client-side logic can't see a "
      "console-level paid charge; that bill = the true backstop.")
sys.exit(rc)
PY
)
rc=$?
printf '%s\n' "$out"
# 🔴 探针没打出抬头 `[canary …] N entries` = 根本没跑到判定那一步 (KeyError / import 崩 / httpx 缺),
#    ⛔ 不许按 rc 落进 FLAGGED —— 2026-09-06 首跑 `KeyError: 'aistore'` 就是这么被记成
#    「FLAGGED rc=1」的。python 侧 excepthook 已把未捕获异常改成 exit 2, 这里是第二道。
case "$out" in
    *"[canary "*) ;;
    *) cron_dead "$ALERTS" "LLM CANARY" "probe-crashed" \
           "python 探针没打出 [canary …] 抬头 (rc=$rc) —— 崩在判定之前, 见 crontab 指向的日志" ;;
esac
# 三态措辞写在这里, ⛔ 不在 crontab 里: 0 全部 billing-safe / 1 有 FLAGGED / 3 注册表过期 /
# 2 仪器故障 —— 上面 shell 层的 cron_dead 到不了这里; 这里的 2 是 python 探针**自报**的
# (全部条目 NO-KEY = 一个请求都没发出去), 同样是「没量到」, ⛔ 不许写成 FLAGGED。
[ "$rc" -ne 2 ] || cron_dead "$ALERTS" "LLM CANARY" "probe-reported-dead" \
    "Python 探针没有可测条目，详见 crontab 指向的日志"
if [ "$rc" -ne 0 ]; then
    echo "LLM CANARY FLAGGED rc=$rc $(date '+%F %T') — $([ "$rc" -eq 3 ] && echo '注册表快照过期(>21d), 重扫控制台' || echo '有条目非 billing-safe, 看日志逐条核对')" >> "$ALERTS"
fi
exit "$rc"
# ── crontab (install on server 47, weekly Mon 09:00) ──
#   0 9 * * 1 bash /www/wwwroot/cretas/code/scripts/deploy/llm-router-billing-canary.sh \
#     >> /www/wwwroot/cretas/logs/llm-canary.log 2>&1
#   ⛔ 不要再接 `|| echo "LLM canary FLAGGED"`: 那会把 rc=2(崩了/venv 不在)和 rc=1(真 FLAGGED)
#      写成同一句话 —— 2026-08-03 ~ 08-31 就是这么把 5 次崩溃记成 5 次账单告警的。
