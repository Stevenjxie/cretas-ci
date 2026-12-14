#!/usr/bin/env bash
# GUARDS=scripts/ai-live-probe/ai_live_probe.py,scripts/ai-live-probe/post-deploy-hook.sh,scripts/ai-live-probe/cases.json,scripts/tests/lib/ai-live-probe-stub.py,scripts/deploy/release-cretas.sh,scripts/deploy/deploy-smartbi-python.sh
# 上线后自动实测关 (scripts/ai-live-probe) 的离线测试 —— ⛔ 不连生产, 全部打本机桩服务器
# (scripts/tests/lib/ai-live-probe-stub.py)。守三件事:
#   A. 三态退出码: 全过 0 / 有失败 1 / 没量到 2 (服务不可达、登录失败、租户不对、0 条执行)。
#      每个红的读数都配一个「一定会发生」的读数 (硬约束 9): 结果文件必有 summary 行。
#   B. 写入真跑的阴性对照会红: confirm 说成功却没落库 / 伪造令牌被接受 / 说话那轮就落库。
#   C. 发布钩子: report 不改退出码、enforce 失败返回非 0、off 不跑; 两个发布脚本真的接上了,
#      且 release-cretas.sh 的调用在 RELEASE_FINAL_STATUS 之后、只在 Java 真部署时跑。
set -uo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
PROBE="$ROOT_DIR/scripts/ai-live-probe/ai_live_probe.py"
HOOK="$ROOT_DIR/scripts/ai-live-probe/post-deploy-hook.sh"
STUB="$ROOT_DIR/scripts/tests/lib/ai-live-probe-stub.py"
LIVE_CASES="$ROOT_DIR/scripts/ai-live-probe/cases.json"
TMP=$(mktemp -d)
STUB_PID=""
cleanup() { [ -n "$STUB_PID" ] && kill "$STUB_PID" 2>/dev/null; rm -rf "$TMP"; }
trap cleanup EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }
ok() { echo "  ok  $*"; }

PY=""
for candidate in python3 python; do
    if command -v "$candidate" >/dev/null 2>&1 && "$candidate" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' >/dev/null 2>&1; then
        PY=$candidate; break
    fi
done
[ -n "$PY" ] || { echo "SKIPPED: 没有 Python 3.8+"; exit 77; }

"$PY" -X utf8 "$ROOT_DIR/scripts/ai-live-probe/test_intent_gate.py" || fail "intent gate unit tests"

# 只用一条只读 case, 让桩保持小; 真套件的 cases.json 另做结构校验 (见 D)。
cat >"$TMP/cases.json" <<'EOF'
{"cases": [{"id": "inventory_both_entries", "entries": ["execute", "stream"], "same_intent_across_entries": true,
  "turns": [{"say": "查库存", "expect": {"status_in": ["SUCCESS"], "intent": "REPORT_INVENTORY", "message_contains": ["库存"]}}]},
 {"id": "report_work_operator", "account": "operator", "entry_accounts": {"stream": "operator2"}, "clean_start": true, "entries": ["execute", "stream"],
  "turns": [{"say": "我要报工，产量100", "expect": {"intent": "WORK_PROCESS_TASK_COMPLETE", "status_in": ["NEED_MORE_INFO"], "message_contains": ["哪一道工序"]}}]},
 {"id": "report_work_viewer_denied", "entries": ["execute", "stream"],
  "required_intent_gate": {"intent": "WORK_PROCESS_TASK_COMPLETE", "permission": "production:read_write"},
  "turns": [{"say": "我要报工，产量100", "expect": {"intent": "WORK_PROCESS_TASK_COMPLETE", "status_in": ["NO_PERMISSION"], "message_contains": ["你没有执行此操作的权限"], "message_not_contains": ["production:read_write"]}}]},
 {"id": "general_cost_question_same_status", "entries": ["execute", "stream"], "same_status_across_entries": true,
  "turns": [{"say": "怎么降低成本？", "expect": {}}]}]}
EOF

start_stub() {  # $1 = STUB_MODE
    [ -n "$STUB_PID" ] && kill "$STUB_PID" 2>/dev/null
    rm -f "$TMP/port" "$TMP/calls.log" "$TMP/calls.log.auth"
    STUB_MODE="$1" "$PY" "$STUB" "$TMP/port" "$TMP/calls.log" &
    STUB_PID=$!
    for _ in $(seq 1 50); do [ -s "$TMP/port" ] && break; sleep 0.1; done
    [ -s "$TMP/port" ] || fail "桩服务器没起来 (mode=$1)"
    BASE="http://127.0.0.1:$(cat "$TMP/port")"
}

run_probe() {  # 其余参数透传; 设 RC / OUT / RESULT
    OUT="$TMP/out.log"
    AI_PROBE_READ_USERNAME=stub_reader AI_PROBE_READ_PASSWORD=stub-pass \
    AI_PROBE_WRITE_USERNAME=stub_writer AI_PROBE_WRITE_PASSWORD=stub-pass \
    AI_PROBE_OPERATOR_USERNAME="${OPERATOR_USER-stub_operator}" AI_PROBE_OPERATOR_PASSWORD="${OPERATOR_PASS-stub-pass}" \
    AI_PROBE_OPERATOR2_USERNAME="${OPERATOR2_USER-stub_operator_b}" AI_PROBE_OPERATOR2_PASSWORD="${OPERATOR2_PASS-stub-pass}" \
        "$PY" -X utf8 "$PROBE" --base "$BASE" --server "" --cases "$TMP/cases.json" \
        --out-dir "$TMP/results" --env-file "$TMP/none.env" --lock-file "$TMP/probe.lock" "$@" >"$OUT" 2>&1
    RC=$?
    RESULT=$(sed -n 's/^AI_LIVE_PROBE_RESULT=//p' "$OUT")
    echo "    $(grep -E '^\[summary\]' "$OUT" || echo '(没有 summary 行!)')   rc=$RC"
    [ -n "$RESULT" ] && [ -s "$RESULT" ] || { cat "$OUT"; fail "没有结果文件 (一定会发生的读数缺失)"; }
    grep -q '"type": "summary"' "$RESULT" || fail "结果文件缺 summary 行"
}

expect_rc() {  # $1=期望 rc  $2=说明
    [ "$RC" = "$1" ] || { cat "$OUT"; fail "$2: 期望 rc=$1, 实为 $RC"; }
    grep -q "^AI_LIVE_PROBE_RC=$1\$" "$OUT" || fail "$2: 回执行 AI_LIVE_PROBE_RC=$1 缺失"
    ok "$2 (rc=$1)"
}

echo "A. 三态退出码"
start_stub pass
run_probe
expect_rc 0 "全过"
grep -q 'write_wechat_create_confirm_cleanup' "$OUT" || fail "全过时写入真跑必须真的跑了"
grep -q 'count before=0 after_confirm=1 after_cleanup=0' "$OUT" || { cat "$OUT"; fail "写入真跑计数不是 0→1→0"; }
grep -c '^POST /api/mobile/F006/ai-intents/confirm' "$TMP/calls.log" | grep -qx 3 \
    || fail "确认调用应恰好 3 次 (伪造 / 正规 / 重放)"
ok "写入真跑 0→1→0, 确认 3 次 (伪造 / 正规 / 重放)"

start_stub stream_drift
run_probe --no-write
expect_rc 1 "流式入口意图漂移"
grep -q 'FAIL.*inventory_both_entries (stream)' "$OUT" || fail "漂移应记在 stream 那条上"
grep -q 'FAIL.*#same_intent' "$OUT" || fail "两入口意图不一致应单独记一条 FAIL"

grep -q 'PASS.*general_cost_question_same_status#same_status' "$OUT" || { cat "$OUT"; fail "全过时两入口同状态那条要真的判过 (PASS)"; }
ok "same_status_across_entries 真的被判了 (全过时 PASS)"

start_stub status_drift
run_probe --no-write
expect_rc 1 "「怎么降低成本？」两入口状态分叉"
grep -q 'FAIL.*general_cost_question_same_status#same_status' "$OUT" || { cat "$OUT"; fail "两入口状态不一致应单独记一条 FAIL"; }
grep -q 'PASS.*general_cost_question_same_status (stream)' "$OUT" || fail "每个入口单看都过 (expect 为空), 只能靠同状态判红"
ok "状态分叉只由 #same_status 打红"

echo "A2. 一线号: 报工用例用一线号, 阴性对照用只读号"
start_stub pass
run_probe --no-write
expect_rc 0 "报工 (一线号) + viewer 被拒 (只读号)"
grep -q 'PASS.*report_work_operator (execute)' "$OUT" && grep -q 'PASS.*report_work_viewer_denied (stream)' "$OUT" || { cat "$OUT"; fail "两条报工相关用例都要真的判过"; }
op_calls=$(grep -c ' stub-token-stub_operator$' "$TMP/calls.log.auth")
op2_calls=$(grep -c ' stub-token-stub_operator_b$' "$TMP/calls.log.auth")
[ "$op_calls" = 1 ] && [ "$op2_calls" = 1 ] || { cat "$TMP/calls.log.auth"; fail "两个入口应各用一个一线号各发 1 次 AI 请求, 实为 $op_calls / $op2_calls"; }
grep -q '^/api/mobile/F006/ai-intents/execute stub-token-stub_operator$' "$TMP/calls.log.auth" || fail "普通入口应走第一个一线号"
grep -q '^/api/mobile/F006/ai-intents/execute/stream stub-token-stub_operator_b$' "$TMP/calls.log.auth" || fail "流式入口应走第二个一线号"
viewer_report=$(grep -c '^/api/mobile/F006/ai-intents/execute.* stub-token-stub_reader$' "$TMP/calls.log.auth")
[ "$viewer_report" -ge 3 ] || fail "只读号应发了 查库存/阴性对照/成本 的请求"
ok "报工两个入口各走一个一线号, viewer 阴性对照走 stub_reader 令牌"

echo "A3. 第二个一线号拿不到 = 那个入口没量到 (rc=2), 不退回共用第一个号, 也不算失败"
second_not_measured() {  # $1 = 说明里应出现的字
    expect_rc 2 "$1"
    grep -q 'NOT_MEASURED.*report_work_operator (stream)' "$OUT" || { cat "$OUT"; fail "流式入口应记 NOT_MEASURED ($1)"; }
    grep -q 'PASS.*report_work_operator (execute)' "$OUT" || { cat "$OUT"; fail "第一个一线号的入口照常量 ($1)"; }
    ! grep -q 'FAIL' "$OUT" || { cat "$OUT"; fail "没量到不许记成失败 ($1)"; }
    grep -q "$1" "$RESULT" || { cat "$RESULT"; fail "结果里要写明原因: $1"; }
    [ "$(grep -c ' stub-token-stub_operator$' "$TMP/calls.log.auth")" = 1 ] || fail "第一个一线号只许发它自己入口的 1 次请求, 不许顶替 ($1)"
    ! grep -q '^/api/mobile/F006/ai-intents/execute/stream stub-token-stub_operator' "$TMP/calls.log.auth" || fail "报工流式入口一次请求都不许发 ($1)"
}
rm -rf "$TMP/results"; start_stub pass
OPERATOR2_USER="" OPERATOR2_PASS="" run_probe --no-write
second_not_measured "缺第二个一线号凭证"
rm -rf "$TMP/results"; start_stub pass
OPERATOR2_USER="stub_operator" run_probe --no-write
second_not_measured "同一个账号"
rm -rf "$TMP/results"; start_stub pass
OPERATOR2_USER="stub_plain_b" run_probe --no-write
second_not_measured "第二个一线号角色"

echo "A4. 上一次跑这条没过 (挂起任务 30 分钟内还在) = 这次不是干净起点, 没量到"
rm -rf "$TMP/results"; mkdir -p "$TMP/results"
printf '%s\n' '{"type": "case", "case": "report_work_operator", "entry": "execute", "result": "FAIL", "account": "stub_operator"}' >"$TMP/results/ai-live-probe-earlier.jsonl"
start_stub pass
run_probe --no-write
expect_rc 2 "上一次没过的账号不是干净起点"
grep -q 'NOT_MEASURED.*report_work_operator (execute)' "$OUT" && grep -q 'PASS.*report_work_operator (stream)' "$OUT" || { cat "$OUT"; fail "只有上一次没过的那个账号记没量到"; }
! grep -q ' stub-token-stub_operator$' "$TMP/calls.log.auth" || fail "不是干净起点时一次 AI 请求都不许发"
rm -rf "$TMP/results"

start_stub viewer_can_report
run_probe --no-write
expect_rc 1 "权限门失效 (viewer 也能报工) 被阴性对照抓到"
grep -q 'FAIL.*report_work_viewer_denied' "$OUT" || { cat "$OUT"; fail "应由 report_work_viewer_denied 打红"; }

start_stub gate_missing
run_probe --no-write
expect_rc 1 "意图权限门配置消失被阴性对照抓到"
grep -q 'FAIL.*report_work_viewer_denied' "$OUT" || fail "缺失门槛应打红"

start_stub pass
OPERATOR_USER="" OPERATOR_PASS="" run_probe --no-write
expect_rc 2 "缺一线号凭证 = 没量到 (不静默跳过)"
grep -q '缺一线号凭证' "$OUT" || fail "要说明缺的是一线号凭证"
! grep -q 'ai-intents' "$TMP/calls.log" || fail "缺一线号凭证时一次 AI 调用都不许发生"

start_stub operator_bad_role
run_probe --no-write
expect_rc 2 "一线号角色不对 = 没量到"
grep -q '不在' "$OUT" || fail "要说明角色不在一线写入角色里"

start_stub bad_login
run_probe
expect_rc 2 "登录 401 = 没量到"

start_stub wrong_tenant
run_probe
expect_rc 2 "登录到别的租户 = 没量到并停"
grep -q 'LIUSHANMEN' "$OUT" || fail "要说出登到了哪个租户"
! grep -q 'ai-intents' "$TMP/calls.log" || fail "租户不对之后一次 AI 调用都不许发生"
ok "租户不对之后 0 次 AI 调用"

kill "$STUB_PID" 2>/dev/null; wait "$STUB_PID" 2>/dev/null; STUB_PID=""
run_probe   # BASE 仍指向刚关掉的端口
expect_rc 2 "服务不可达 = 没量到"

start_stub pass
run_probe --no-write --only __no_such_case__
expect_rc 2 "0 条执行 = 没量到"

echo "B. 写入真跑的阴性对照会红"
start_stub write_no_persist
run_probe --only __no_such_case__
expect_rc 1 "confirm 说成功但没落库"
grep -q 'BAD 回查: 计数 +1' "$OUT" || fail "应由回查那一步打红"

start_stub forged_accepted
run_probe --only __no_such_case__
expect_rc 1 "伪造令牌被接受"
grep -q 'BAD 阴性对照③' "$OUT" || fail "应由阴性对照③打红"
grep -q 'after_cleanup=0' "$OUT" || fail "失败时也必须清理干净"

start_stub forged_says_ok
run_probe --only __no_such_case__
expect_rc 1 "伪造令牌回成功 (哪怕没落库)"
grep -q 'BAD 阴性对照③' "$OUT" || fail "伪造令牌拿到成功答复本身就该打红"

start_stub write_on_say
run_probe --only __no_such_case__
expect_rc 1 "说话那轮就落库"
grep -q 'BAD 阴性对照①' "$OUT" || fail "应由阴性对照①打红"
! grep -q '^POST /api/mobile/F006/ai-intents/confirm' "$TMP/calls.log" || fail "阴性对照①失败后不许再去确认"
grep -q 'after_cleanup=0' "$OUT" || fail "提前失败也必须把 QA-PROBE 行清掉"
ok "提前失败: 0 次确认 + 清理干净"

echo "B2. 残留清理 / 结果不明 / 并发锁 / 整体 deadline"
start_stub leftovers
run_probe --only __no_such_case__
expect_rc 0 "只清 30 分钟以前的残留"
grep -q '^DELETE .*/wechat-record/101$' "$TMP/calls.log" || fail "2 小时前的 QA-PROBE 残留应被删"
! grep -q '^DELETE .*/wechat-record/102$' "$TMP/calls.log" || fail "刚写的 QA-PROBE 行 (可能是别人在跑) 不许删"
ok "残留: 旧的删、新的留"

start_stub confirm_drop
run_probe --only __no_such_case__
expect_rc 1 "正规确认无答复"
n_confirm=$(grep -c '^POST /api/mobile/F006/ai-intents/confirm' "$TMP/calls.log")
[ "$n_confirm" = 2 ] || fail "确认无答复后不许重放 (应 2 次: 伪造 + 正规, 实为 $n_confirm)"
grep -q '"not_measured"' "$RESULT" || fail "跳过重放要记进 not_measured"
grep -q 'after_cleanup=0' "$OUT" || fail "结果不明也要按标记清理"
ok "确认无答复: 不重放、记没量到、照样清理"

start_stub pass
printf 'pid=999 at=now\n' >"$TMP/probe.lock"
run_probe --only __no_such_case__
expect_rc 2 "写入锁被占用"
grep -q '被占用' "$OUT" || fail "要说明锁被占用"
! grep -q 'ai-intents/preview' "$TMP/calls.log" || fail "拿不到锁不许开始写入"
[ -f "$TMP/probe.lock" ] || fail "不许删别人的锁"
rm -f "$TMP/probe.lock"
run_probe --only __no_such_case__
expect_rc 0 "锁释放后照常"
[ ! -f "$TMP/probe.lock" ] || fail "跑完要释放自己的锁"
ok "锁: 占用 ⇒ rc=2 且 0 次写入; 自己的锁跑完释放"

start_stub slow
run_probe --no-write --deadline-seconds 1
expect_rc 2 "超过整体 deadline"
grep -q 'deadline' "$OUT" || fail "要说明是 deadline 停下的"

echo "C. 发布钩子"
mkdir -p "$TMP/hook"
cp "$HOOK" "$TMP/hook/post-deploy-hook.sh"
printf 'import os, sys, time\nprint("FAKE_PROBE", " ".join(sys.argv[1:]))\ntime.sleep(int(os.environ.get("FAKE_SLEEP", "0")))\nsys.exit(int(os.environ.get("FAKE_RC", "0")))\n' >"$TMP/hook/ai_live_probe.py"
hook_run() {  # $1=AI_LIVE_PROBE  $2=FAKE_RC ; 设 HRC / HOUT
    HOUT="$TMP/hook.log"
    ( set -euo pipefail; AI_LIVE_PROBE="$1" FAKE_RC="$2"; export AI_LIVE_PROBE FAKE_RC
      # shellcheck source=/dev/null
      source "$TMP/hook/post-deploy-hook.sh"; ai_live_probe_after_deploy python abc123 ) >"$HOUT" 2>&1
    HRC=$?
}
hook_run report 1
[ "$HRC" = 0 ] || { cat "$HOUT"; fail "report 模式失败也不改退出码"; }
grep -q 'AI_LIVE_PROBE_GATE=failed' "$HOUT" || fail "report 模式也要打 GATE=failed"
grep -q -- '--expect-python-commit abc123' "$HOUT" || fail "Python 发布提交没透传给套件"
ok "report: 失败只报告 (rc=0, GATE=failed, 透传发布提交)"
hook_run enforce 1
[ "$HRC" != 0 ] || { cat "$HOUT"; fail "enforce 模式失败必须返回非 0"; }
grep -q '回滚 Python' "$HOUT" || fail "enforce 失败要给回滚提示"
ok "enforce: 失败返回 $HRC + 回滚提示"
hook_run enforce 2
[ "$HRC" != 0 ] && grep -q 'AI_LIVE_PROBE_GATE=not-measured' "$HOUT" || fail "没量到在 enforce 下也是非 0 + not-measured"
ok "enforce: 没量到同样拦下"
hook_run enforce 0
[ "$HRC" = 0 ] && grep -q 'AI_LIVE_PROBE_GATE=passed' "$HOUT" || fail "全过应 rc=0 + passed"
ok "enforce: 全过放行"
hook_run off 1
[ "$HRC" = 0 ] && grep -q 'AI_LIVE_PROBE_GATE=skipped' "$HOUT" && ! grep -q FAKE_PROBE "$HOUT" || fail "off 不跑且留痕"
ok "off: 不跑, 留痕"
if command -v timeout >/dev/null 2>&1; then
    AI_LIVE_PROBE_TIMEOUT=2 FAKE_SLEEP=20 hook_run report 0
    [ "$HRC" = 0 ] && grep -q 'AI_LIVE_PROBE_TIMEOUT_HIT=2s' "$HOUT" && grep -q 'AI_LIVE_PROBE_GATE=not-measured' "$HOUT" \
        || { cat "$HOUT"; fail "整体超时应硬杀并记没量到 (report 不改退出码)"; }
    ok "整体超时: 2s 硬杀 ⇒ not-measured"
else
    echo "  (本机没有 timeout 命令, 只靠套件自己的 deadline —— 见 B2 deadline 用例)"
fi
hook_run report 0
grep -q -- '--deadline-seconds' "$HOUT" || fail "钩子要把 deadline 传给套件"

echo "C2. 两个发布脚本接上了"
REL="$ROOT_DIR/scripts/deploy/release-cretas.sh"
PYD="$ROOT_DIR/scripts/deploy/deploy-smartbi-python.sh"
# 不经管道 (test-pipeline-tail-swallows-rc): 先落变量, 再用 bash 取最后一行 / 行号
final_hits=$(grep -n "^printf 'RELEASE_FINAL_STATUS=%s\\\\n' \"\$FINAL_STATUS\"$" "$REL") || fail "release-cretas.sh 找不到 RELEASE_FINAL_STATUS 行"
final_hits=${final_hits##*$'\n'}
final_line=${final_hits%%:*}
call_hits=$(grep -n 'ai_live_probe_after_deploy java' "$REL") || fail "release-cretas.sh 没调用钩子"
call_line=${call_hits%%:*}
[ -n "$final_line" ] && [ -n "$call_line" ] || fail "release-cretas.sh 找不到 RELEASE_FINAL_STATUS 行或钩子调用 (final=$final_line call=$call_line)"
[ "$call_line" -gt "$final_line" ] || fail "钩子必须在最后一次 RELEASE_FINAL_STATUS 之后 (那一行仍恰好 1 次)"
grep -q 'if \[ "\$JAVA_DEPLOY_OUTCOME" = deployed \]' "$REL" || fail "release-cretas.sh 只在 Java 真部署时跑实测关"
grep -q 'ai_live_probe_after_deploy python "\$RELEASE_COMMIT"' "$PYD" || fail "deploy-smartbi-python.sh 没接上 (或没传 RELEASE_COMMIT)"
grep -c 'scripts/ai-live-probe/post-deploy-hook.sh' "$REL" "$PYD" | grep -q ':0$' && fail "有发布脚本没 source 钩子"
ok "release-cretas.sh: 在 RELEASE_FINAL_STATUS(第 $final_line 行) 之后第 $call_line 行, 只在 Java deployed 时; deploy-smartbi-python.sh: 传 RELEASE_COMMIT"
bash -n "$REL" && bash -n "$PYD" && bash -n "$HOOK" || fail "语法错误"

echo "D. 真套件 cases.json 结构"
"$PY" - "$ROOT_DIR/scripts/ai-live-probe/cases.json" <<'EOF' || fail "cases.json 结构不对"
import json, sys
cases = json.load(open(sys.argv[1], encoding="utf-8"))["cases"]
ids = [c["id"] for c in cases]
assert len(ids) == len(set(ids)), "case id 重复"
need = {"inventory_both_entries", "clarify_then_pick_1", "report_work_suspend_resume",
        "report_work_lists_processes_first", "report_work_viewer_denied", "report_work_stats_is_query", "general_cost_question_same_status"}
assert need <= set(ids), "缺必备话术: %s" % (need - set(ids))
for c in cases:
    assert set(c["entries"]) <= {"execute", "stream"} and c["entries"], c["id"]
    assert c["turns"] and all(
        (bool(t.get("say")) != bool(t.get("pick_intent"))) and isinstance(t.get("expect"), dict)
        for t in c["turns"]
    ), c["id"]
    for key in (c.get("pending") or {}):
        assert key in c["entries"] or key == "*", (c["id"], key)
by_id = {c["id"]: c for c in cases}
for cid in ("report_work_suspend_resume", "report_work_lists_processes_first"):
    assert by_id[cid].get("account") == "operator", cid + " 必须用一线号 (viewer 被 production:read_write 拒, #1816)"
    assert by_id[cid].get("entry_accounts") == {"stream": "operator2"}, cid + " 两个入口必须各用一个一线号 (挂起任务按用户存, 共用会互相留下)"
assert by_id["report_work_suspend_resume"].get("clean_start") is True, "挂起恢复用例必须要求干净起点"
neg = by_id["report_work_viewer_denied"]
assert neg.get("account", "reader") == "reader" and neg["entries"] == ["execute", "stream"], "阴性对照必须用只读号、两入口"
exp = neg["turns"][0]["expect"]
assert neg["required_intent_gate"] == {"intent": "WORK_PROCESS_TASK_COMPLETE", "permission": "production:read_write"}, neg
assert exp["status_in"] == ["NO_PERMISSION"] and "你没有执行此操作的权限" in exp["message_contains"] and "production:read_write" in exp["message_not_contains"], exp
for c in cases:
    assert c.get("account", "reader") in ("reader", "operator"), c["id"]
inv = next(c for c in cases if c["id"] == "inventory_both_entries")
assert inv["entries"] == ["execute", "stream"] and inv["same_intent_across_entries"], "查库存必须两入口同意图"
cost = next(c for c in cases if c["id"] == "general_cost_question_same_status")
assert cost["entries"] == ["execute", "stream"] and cost.get("same_status_across_entries") is True, "「怎么降低成本？」必须两入口同状态"
assert cost["turns"][0]["say"] == "怎么降低成本？", cost["turns"][0]["say"]
print("cases=%d ok" % len(cases))
EOF
ok "cases.json 含 7 条必备话术, pending 只挂在存在的入口上"

echo "E. 客户购买历史结果判据"
"$PY" -X utf8 - "$PROBE" "$ROOT_DIR/scripts/ai-live-probe/cases.json" <<'EOF' || fail "客户历史结果判据"
import json
import runpy
import sys

check_turn = runpy.run_path(sys.argv[1])["check_turn"]
with open(sys.argv[2], encoding="utf-8") as cases_file:
    cases = json.load(cases_file)["cases"]
case = next(case for case in cases if case["id"] == "clarify_then_pick_1")
expect = case["turns"][1]["expect"]
intent = "CUSTOMER_PURCHASE_HISTORY"
previous = {"data": {"suggestedActions": [
    {"actionCode": "SELECT_INTENT", "parameters": {"intentCode": intent}},
    {"actionCode": "SELECT_INTENT", "parameters": {"intentCode": "CUSTOMER_LIST"}},
]}}

def check(status, message, expectation=expect, **extra):
    return check_turn(expectation, {"http": 200, "data": {
        "status": status, "intentCode": intent, "message": message, **extra,
    }}, previous)

assert not check("NEED_MORE_INFO", "要查哪个客户？")
assert not check("NEED_CLARIFICATION", "请提供客户名称。")
assert check("NEED_MORE_INFO", "请说清楚一些。")
assert check("SUCCESS", "没有购买记录", resultData={"customerId": "fake", "purchaseHistory": []})
assert any("文案不应含「执行过程中出现异常」" in issue
           for issue in check("NEED_MORE_INFO", "要查哪个客户？", formattedText="执行过程中出现异常"))
assert any("文案不应含「执行过程中出现异常」" in issue
           for issue in check("FAILED", "执行过程中出现异常，请稍后重试。"))

explicit = dict(expect, customer_history_outcome={"customerId": "fixture-customer", "orderNumber": "SO-42"})
history = {"customerId": "fixture-customer", "purchaseHistory": [{"orderNumber": "SO-42"}]}
assert not check("SUCCESS", "已查到客户购买历史", explicit, resultData=history)
assert check("SUCCESS", "已查到客户购买历史", explicit, resultData=dict(history, customerId="other"))
assert check("SUCCESS", "已查到客户购买历史", explicit, resultData=dict(history, purchaseHistory=[]))
print("customer_history_outcome: 9 assertions passed")
EOF

echo "F. 同一澄清选项在两个真实探针入口使用不同序号"
start_stub pass
run_probe --no-write --cases "$LIVE_CASES" --only clarify_then_pick_1
expect_rc 0 "execute 回 2、stream 回 3，均选中客户购买历史"
"$PY" -X utf8 - "$RESULT" <<'EOF' || fail "两入口实际发出的序号与最终意图"
import json, sys
with open(sys.argv[1], encoding="utf-8") as source:
    records = [json.loads(line) for line in source]
actual = {r["entry"]: (r["result"], r["turns"][1]["say"], r["final_intent"], r["final_status"])
          for r in records if r["type"] == "case"}
expected = ("CUSTOMER_PURCHASE_HISTORY", "NEED_MORE_INFO")
assert actual == {"execute": ("PASS", "2", *expected), "stream": ("PASS", "3", *expected)}, actual
print(actual)
EOF

"$PY" -X utf8 - "$LIVE_CASES" "$TMP/wrong-choice.json" <<'EOF' || fail "构造错选序号对照"
import json, sys
with open(sys.argv[1], encoding="utf-8") as source:
    case = next(c for c in json.load(source)["cases"] if c["id"] == "clarify_then_pick_1")
reply = case["turns"][1]
assert reply.pop("pick_intent") == reply["expect"]["intent"] == "CUSTOMER_PURCHASE_HISTORY"
reply["say"] = "1"
with open(sys.argv[2], "w", encoding="utf-8") as target:
    json.dump({"cases": [case]}, target)
EOF
run_probe --no-write --cases "$TMP/wrong-choice.json"
expect_rc 1 "阴性对照：两入口实际回 1 并选中 ORDER_LIST"
for entry in execute stream; do
    grep -E "FAIL.*clarify_then_pick_1 \($entry\).*SUCCESS:ORDER_LIST" "$OUT" || fail "$entry 错选应打红"
done
grep -F '第2轮「1」: intent=ORDER_LIST 应为 CUSTOMER_PURCHASE_HISTORY' "$OUT" || fail "阴性对照应由预期意图判红"

start_stub clarify_missing
run_probe --no-write --cases "$LIVE_CASES" --only clarify_then_pick_1
expect_rc 1 "两入口缺客户购买历史都失败"
grep -c '^POST /api/mobile/F006/ai-intents/execute' "$TMP/calls.log" | grep -qx 2 \
    || fail "缺目标时只应发送两个入口各自的首轮请求"
grep -q '澄清候选中应恰有一个 CUSTOMER_PURCHASE_HISTORY' "$OUT" || fail "缺目标应说明原因"

echo "PASS: test-ai-live-probe"
