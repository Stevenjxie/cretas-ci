#!/usr/bin/env bash
# worktree-hygiene.sh 回归：cretas-deploy-* 发布目录永远 KEEP(保护)，普通的干净 detached worktree 仍判 REMOVABLE（阴性对照）。
# 来历：12-06 15:4x 定时清理收掉 D:/cretas-deploy-1206a，18:00 发布 CD_FAIL。
# 用法: bash .claude/tools/__tests__/test-worktree-hygiene-deploy-keep.sh   (退出码 0 = 全过)
set -u
SCRIPT="$(cd "$(dirname "$0")/.." && pwd)/worktree-hygiene.sh"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
fail=0; pass=0
ok()  { pass=$((pass+1)); echo "PASS $1"; }
bad() { fail=$((fail+1)); echo "FAIL $1"; }
g() { git -c user.email=t@t -c user.name=t "$@"; }

g init -q -b main "$T/repo"
cd "$T/repo" || exit 2
echo a > a && g add a && g commit -qm A
g update-ref refs/remotes/origin/main HEAD
g worktree add -q --detach "$T/cretas-deploy-test1" HEAD
g worktree add -q --detach "$T/plain-wt" HEAD

for mode in --check --apply; do
  out="$(WH_NO_RECENT=1 WH_DRY=1 WH_SESSIONS_DIR="$T/no-sessions" bash "$SCRIPT" "$mode" 2>&1)"
  echo "$out" | grep -q 'KEEP(保护).*cretas-deploy-test1' \
    && ok "$mode: cretas-deploy-* -> KEEP(保护)" || bad "$mode: 发布目录没被保护: $(echo "$out" | grep cretas-deploy)"
  echo "$out" | grep -q 'REMOVABLE.*plain-wt' \
    && ok "$mode: 普通干净 worktree -> REMOVABLE (阴性对照)" || bad "$mode: 阴性对照没判 REMOVABLE: $(echo "$out" | grep plain-wt)"
done
[ -d "$T/cretas-deploy-test1" ] && [ -d "$T/plain-wt" ] && ok "WH_DRY=1 下两个目录都还在" || bad "WH_DRY=1 下有目录被删"

echo "pass=$pass fail=$fail"
[ "$fail" = 0 ]
