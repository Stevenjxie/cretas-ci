#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/../.." || exit 2
# Never let an unexpected runner startup failure authorize a release.
rc=0
node tests/e2e-frontline-click/run.mjs "$@" || rc=$?
case "$rc" in
    0|1) exit "$rc" ;;
    *) exit 2 ;;
esac
