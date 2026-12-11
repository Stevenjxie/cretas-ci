#!/usr/bin/env bash
# LOCAL-STAGE-RUNNER-SELFREFRESH-1212: CretasLocalStageFollowMain runs follow-main.ps1 from
# a copy under cretas-stage-control/runner/ that was refreshed only by `-Register`. It stayed
# on 11-28 scripts for two weeks, so fixes on main never reached it. follow-main.ps1 must run
# up.ps1/smoke.ps1 from a per-SHA materialization of the SHA it is about to test, and a
# materialization failure must stay up=2 (not measured) instead of falling back to the copy.
set -euo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
FOLLOW="${FOLLOW_MAIN_PS1:-$ROOT_DIR/scripts/stage/follow-main.ps1}"

fail() { echo "FAIL: $*" >&2; exit 1; }

[ -f "$FOLLOW" ] || fail "follow-main.ps1 is gone: $FOLLOW"
[ -f "$ROOT_DIR/scripts/stage/follow-main.vbs" ] || fail "follow-main.vbs is gone"

# Strip full-line comments so a comment cannot satisfy or trip a check.
code=$(grep -v '^[[:space:]]*#' "$FOLLOW" || true)

# 1. up/smoke must not be launched from the runner's own directory.
if printf '%s\n' "$code" | grep -En "(up|smoke)\.ps1" | grep -F 'PSScriptRoot' >/dev/null; then
    fail "up.ps1/smoke.ps1 is invoked from \$PSScriptRoot (stale runner copy)"
fi

# 2. both must be invoked from the per-SHA materialized directory.
for tool in up smoke; do
    printf '%s\n' "$code" | grep -En "^[[:space:]]*&[[:space:]]*\(Join-Path \\\$stageSource '$tool\.ps1'\)" >/dev/null \
        || fail "$tool.ps1 is not invoked from \$stageSource"
done

# 3. \$stageSource comes from materializing the resolved SHA with git archive (byte-safe, no checkout).
printf '%s\n' "$code" | grep -En '^[[:space:]]*\$stageSource = Install-StageSource \$sha' >/dev/null \
    || fail "\$stageSource is not assigned from Install-StageSource \$sha"
printf '%s\n' "$code" | grep -F 'archive --format=zip' | grep -F '$Sha scripts/stage' >/dev/null \
    || fail "Install-StageSource does not git-archive scripts/stage at the SHA"
printf '%s\n' "$code" | grep -F "'runner-src'" >/dev/null || fail "per-SHA dir runner-src is gone"
printf '%s\n' "$code" | grep -E 'Select-Object -Skip 3' >/dev/null || fail "pruning to the last 3 dirs is gone"

# 4. materialization precedes the ledger 'running' row and up.ps1, inside the same try
#    (a throw lands in the catch: up stays 2, no fallback).
install_line=$(printf '%s\n' "$code" | grep -n '\$stageSource = Install-StageSource' | head -1 | cut -d: -f1)
running_line=$(printf '%s\n' "$code" | grep -n "Add-StageLedger 'running'" | head -1 | cut -d: -f1)
[ -n "$install_line" ] && [ -n "$running_line" ] && [ "$install_line" -lt "$running_line" ] \
    || fail "materialization must come before the 'running' ledger row"
if printf '%s\n' "$code" | grep -E 'catch' | grep -E 'Install-StageSource|PSScriptRoot' >/dev/null; then
    fail "a catch around materialization could fall back silently"
fi

# 5. -Register copies the launcher and verifies the required runner files.
printf '%s\n' "$code" | grep -F "'.vbs'" >/dev/null || fail "-Register no longer copies .vbs"
for f in follow-main.ps1 follow-main.vbs common.ps1; do
    printf '%s\n' "$code" | grep -F "'$f'" >/dev/null || fail "-Register does not verify $f in the runner"
done

# 6. follow-main.ps1 itself is the only thing the runner still loads from $PSScriptRoot.
refs=$(printf '%s\n' "$code" | grep -c 'PSScriptRoot' || true)
[ "$refs" -eq 3 ] || fail "expected 3 \$PSScriptRoot uses (default Repository, common.ps1, register copy), got $refs"

echo "PASS: follow-main.ps1 runs up/smoke from the per-SHA materialized scripts/stage"
