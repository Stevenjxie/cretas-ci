#!/usr/bin/env bash
set -eu
cd -- "$(dirname -- "$0")/../.."
command -v pwsh.exe >/dev/null || { echo 'PowerShell 7.4+ required' >&2; exit 2; }
export TMP="$PWD/tmp/stage" TEMP="$PWD/tmp/stage"
exec pwsh.exe -NoProfile -File scripts/stage/stage-health.ps1 "$@"
