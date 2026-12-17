#!/usr/bin/env bash
# GUARDS=scripts/cron/cron-common.sh,scripts/cron/probe-llm-registry.sh,scripts/deploy/llm-router-billing-canary.sh
set -eu
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d)
trap 'rm -f "$tmp/alerts" && rmdir "$tmp"' EXIT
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
    for clock in 0629 0630 0700 0929 0930 2359; do
        export clock
        : > "$tmp/alerts"
        if bash "$script" --scheduled; then exit 1; else test "$?" = 2; fi
        case "$clock" in
            0630|0700|0929) grep -q 'requests=0 daily_cap=0' "$tmp/alerts" ;;
            *) grep -q 'reason=outside-window' "$tmp/alerts" ;;
        esac
        grep -q 'NOT-MEASURED rc=2' "$tmp/alerts"
    done
done
echo 'PASS 12 scheduled probe boundaries'
