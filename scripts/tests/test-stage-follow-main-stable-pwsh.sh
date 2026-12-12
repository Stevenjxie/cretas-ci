#!/usr/bin/env bash
# STAGE-PWSH-PATH-1212: CretasLocalStageFollowMain must be registered with a launcher path
# that survives PowerShell updates, and never under Windows PowerShell 5.1.
# - 2026-12-12 06:46-09:55 every run failed: the task had been registered from 5.1, which
#   cannot parse the stage scripts' PowerShell 7 syntax.
# - The re-registration then pinned the running pwsh's own path
#   (...\WindowsApps\Microsoft.PowerShell_7.7.0.0_x64__...\pwsh.exe), which is versioned and
#   disappears on the next Store update.
set -euo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
FOLLOW="${FOLLOW_MAIN_PS1:-$ROOT_DIR/scripts/stage/follow-main.ps1}"

fail() { echo "FAIL: $*" >&2; exit 1; }

[ -f "$FOLLOW" ] || fail "follow-main.ps1 is gone: $FOLLOW"
codefile=$(mktemp)
trap 'rm -f "$codefile"' EXIT
grep -v '^[[:space:]]*#' "$FOLLOW" > "$codefile" || true
code=$(cat "$codefile")

# 1. The task host must not be the current process's own (versioned) path.
if printf '%s\n' "$code" | grep -En 'Get-Process[^|]*\$PID[^|]*\)\.Path' >/dev/null; then
    fail "task host is taken from the running process path (versioned under WindowsApps)"
fi
if printf '%s\n' "$code" | grep -En 'Microsoft\.PowerShell_[0-9]' >/dev/null; then
    fail "a versioned WindowsApps PowerShell package path is hard-coded"
fi

# 2. Registration resolves the host through the stable resolver, before taking the stage lock.
reg_line=$(grep -n -m1 '^if (\$Register) {' "$codefile" || true); reg_line=${reg_line%%:*}
host_line=$(grep -n -m1 '\$hostExe = Resolve-StableStageHost' "$codefile" || true); host_line=${host_line%%:*}
lock_line=$(grep -n -m1 '\$lock = Enter-StageLock' "$codefile" || true); lock_line=${lock_line%%:*}
[ -n "$reg_line" ] && [ -n "$host_line" ] && [ -n "$lock_line" ] \
    || fail "missing -Register block, Resolve-StableStageHost call or stage lock"
[ "$host_line" -gt "$reg_line" ] && [ "$host_line" -lt "$lock_line" ] \
    || fail "Resolve-StableStageHost must run inside -Register before the stage lock (reg=$reg_line host=$host_line lock=$lock_line)"
printf '%s\n' "$code" | grep -En '`"\$hostExe`"' >/dev/null || fail "task action does not use \$hostExe"

# 3. The resolver refuses PowerShell < 7 and only offers stable launchers.
fn=$(awk '/^function Resolve-StableStageHost/{f=1} f{print} f&&/^}/{exit}' "$codefile")
[ -n "$fn" ] || fail "Resolve-StableStageHost is not defined"
printf '%s\n' "$fn" | grep -E 'PSVersion\.Major -lt 7' | grep -q throw 2>/dev/null \
    || printf '%s\n' "$fn" | grep -A2 -E 'PSVersion\.Major -lt 7' | grep -q throw \
    || fail "resolver does not throw under PowerShell < 7"
printf '%s\n' "$fn" | grep -F "Microsoft\\WindowsApps\\pwsh.exe" >/dev/null || fail "resolver lacks the App Execution Alias launcher"
printf '%s\n' "$fn" | grep -F "PowerShell\\7\\pwsh.exe" >/dev/null || fail "resolver lacks the machine-wide pwsh launcher"
printf '%s\n' "$fn" | grep -q 'throw "No stable pwsh launcher' || fail "resolver does not fail when no stable launcher exists"

echo "PASS: stage follow-main registers with a stable PowerShell 7 launcher"
