#!/usr/bin/env bash
# Exercise the real release dispatch with isolated receipts and no network/deployment.
set -euo pipefail
cd "$(dirname "$0")/../.."
PROJECT_ROOT=$PWD
HEAD_SHA=$(git rev-parse HEAD)
tree=$(git rev-parse HEAD:web-admin)
mkdir -p tmp
RUN_LOG_DIR=$(mktemp -d "$PWD/tmp/click-release.XXXXXX")
REPORT_ROOT=$RUN_LOG_DIR
export HOME=$RUN_LOG_DIR USERPROFILE=$RUN_LOG_DIR
if command -v cygpath >/dev/null; then export USERPROFILE=$(cygpath -w "$RUN_LOG_DIR"); fi
FRONTLINE_LEDGER=$RUN_LOG_DIR/release-requests.md
EMERGENCY_SKIP_FRONTLINE_CLICK=false
source <(sed -n '/^frontline_cost_seconds() {/,/^}/p; /^frontline_deployed_tree() {/,/^}/p; /^frontline_warn_only() {/,/^}/p; /^require_frontline_click() {/,/^}/p; /^run_deploy_phase() {/,/^}/p' scripts/deploy/release-cretas.sh)
validate_or_build_java_once(){ :; }
validate_or_build_web_once(){ :; }
validate_or_build_both(){ :; }
ensure_exact_main_after_artifacts(){ :; }
deploy_java(){ hit=java; }
deploy_web(){ hit=web; }
detect_parallel_risk(){ :; }
run_parallel_deploy(){ hit=parallel; }
run_sequential_deploy(){ hit=sequential; }
capture_verification(){ :; }
CURL_FAIL=false
curl(){
    if [ "$CURL_FAIL" = true ]; then return 22; fi
    if [[ "$*" = *13010* ]]; then
        printf '{"status":"up","sha":"%s"}' "$HEAD_SHA"
    else
        local out= prev=
        for a in "$@"; do [ "$prev" = -o ] && out=$a; prev=$a; done
        if [ -n "$out" ]; then printf '%s' offline-index >"$out"; else printf '%s' offline-index; fi
    fi
}
BUILD_MODE=test
PARALLEL_REJECTION=
PARALLEL_CONFIRM=
[[ $(frontline_cost_seconds) = 255 ]]
# A failed curl must fail both probes (no pipe tail swallowing the rc).
CURL_FAIL=true
if frontline_cost_seconds >/dev/null; then exit 1; fi
if frontline_deployed_tree >/dev/null 2>&1; then exit 1; fi
CURL_FAIL=false
frontline_cost_seconds(){ echo "$cost"; }
blocked(){
    hit=none
    if run_deploy_phase; then exit 1; fi
    [[ $hit = none ]]
    echo "BLOCKED $COMPONENTS cost=$cost"
}
report(){
    local hash
    hash=$(printf '%s' offline-index | sha256sum | awk '{print $1}')
    mkdir -p "$REPORT_ROOT/logs-fixture"
    printf '{"format":"cretas-web-deploy-report-v1","exit_code":0,"result":"SUCCESS","web_tree":"%s","index_sha256":"%s","four_way_hashes":{"local":"%s","server":"%s","gateway_http":"%s","public_https":"%s"}}\n' \
        "$1" "$hash" "$hash" "$hash" "$hash" "$hash" >"$REPORT_ROOT/logs-fixture/web-deploy-report.json"
}
cost=900
report "$tree"
for COMPONENTS in web both none; do blocked; done
COMPONENTS=java
run_deploy_phase
[[ $hit = java ]]
COMPONENTS=both
cost=901
run_deploy_phase
[[ $hit = sequential ]]
grep -F 'frontline unchanged' "$RUN_LOG_DIR/frontline-click.log"
report "$(git rev-parse '5fc6860668^:web-admin')"
blocked
PARALLEL_CONFIRM=YES-INDEPENDENT-SERVICES
blocked
EMERGENCY_SKIP_FRONTLINE_CLICK=true
FRONTLINE_REASON='offline audit check'
touch "$FRONTLINE_LEDGER"
run_deploy_phase
[[ $hit = parallel && $(wc -l <"$FRONTLINE_LEDGER") = 1 ]]
grep -F -- "--emergency-skip-frontline-click who=$(whoami) HEAD=$HEAD_SHA web_tree=$tree reason=$FRONTLINE_REASON" "$FRONTLINE_LEDGER"
FRONTLINE_LEDGER=$RUN_LOG_DIR
blocked
FRONTLINE_LEDGER=$RUN_LOG_DIR/release-requests.md
# Fail the actual append on an existing file (e.g. disk full).
printf(){
    if [[ ${2:-} == *--emergency-skip-frontline-click* ]]; then return 1; fi
    builtin printf "$@"
}
blocked
unset -f printf
[[ $(wc -l <"$FRONTLINE_LEDGER") = 1 ]]
echo 'PASS release dispatch, threshold, audit and failed append'
