#!/usr/bin/env bash
set -euo pipefail

dir=$(cd "$(dirname "$0")" && pwd)
ROOT=$(mktemp -d)
export ROOT
pids=()
cleanup() {
    for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; done
    rm -rf "$ROOT"
}
trap cleanup EXIT
sed -n '/^# SLOT_FUNCTIONS_BEGIN$/,/^# SLOT_FUNCTIONS_END$/p' "$dir/remote-java-build-worker.sh" > "$ROOT/functions.sh"
source "$ROOT/functions.sh"

hold_slot() {
    bash -c 'source "$ROOT/functions.sh"; acquire_slot || exit 1; printf "%s\n" "$SLOT" > "$ROOT/slot.$1"; trap '\''rm -rf "$LOCK"; exit'\'' TERM; while :; do sleep 1; done' _ "$1" &
    pids+=("$!")
}
wait_for() {
    local path=$1 i
    for ((i=0; i<100; i++)); do [ -s "$path" ] && return 0; sleep 0.1; done
    echo "FAIL: timed out waiting for $path" >&2; exit 1
}

hold_slot a
hold_slot b
wait_for "$ROOT/slot.a"
wait_for "$ROOT/slot.b"
slots=$(cat "$ROOT/slot.a" "$ROOT/slot.b" | sort | tr '\n' ' ')
[ "$slots" = '1 2 ' ] || { echo "FAIL: slots=$slots" >&2; exit 1; }
echo 'PASS: concurrent holders acquired slots 1 and 2'
if acquire_slot; then echo 'FAIL: third holder acquired a slot' >&2; exit 1; fi
echo 'PASS: third holder refused busy'

for pid in "${pids[@]}"; do kill "$pid"; wait "$pid" || true; done
pids=()
mkdir "$ROOT/.build.lock.1"
printf '99999999\n' > "$ROOT/.build.lock.1/pid"
acquire_slot
[ "$SLOT" = 1 ] && [ "$(cat "$LOCK/pid")" = "$$" ] || { echo 'FAIL: stale slot not reclaimed' >&2; exit 1; }
rm -rf "$LOCK"
echo 'PASS: dead holder slot reclaimed'
