#!/usr/bin/env bash
# GUARDS=scripts/ops/backup-db.sh
set -euo pipefail

mock_error() {
    printf '%s\n' 'older diagnostic outside the stderr tail' \
        'AccessKeyId=fixture-redact' 'SECRET=fixture-redact' 'session_token=fixture-redact' \
        'request failed at https://storage.invalid/fixture-redact' "$1" >&2
    return 1
}

mock_command() {
    case "${0##*/}" in
        sudo)
            [[ "$1 $2 $3" == '-u postgres pg_dump' ]]
            printf 'fixture for %s\n' "$4"
            ;;
        age)
            [[ "$1" == -r && "$3" == -o && "$4" == "$5.age" ]]
            printf 'age\n' >> "$FIXTURE/calls"
            printf 'age-encryption.org/v1\n%s\n' "$(wc -l < "$FIXTURE/calls")" > "$4"
            cat "$5" >> "$4"
            ;;
        ossutil64)
            printf 'oss %s\n' "$1" >> "$FIXTURE/calls"
            case "$1" in
                cp)
                    [[ "$3" == oss://cretas-server-backup/cretas-prod/*.sql.gz.age ]]
                    [[ "$(head -c 21 "$2")" == 'age-encryption.org/v1' ]]
                    [[ "$MODE" != oss-fail || "$3" != */cretas_prod_db_* ]] || mock_error 'OSS copy connection refused' || return 1
                    cp "$2" "$FIXTURE/oss/${3##*/}"
                    ;;
                stat)
                    [[ "$MODE" != stat-fail || "$2" != */cretas_prod_db_* ]] || mock_error 'OSS stat connection refused' || return 1
                    printf 'Content-Length: %s\n' "$(stat -c %s "$FIXTURE/oss/${2##*/}")"
                    ;;
                ls) [[ "$2" == oss://cretas-server-backup/cretas-prod/ ]] ;;
                *) return 99 ;;
            esac
            ;;
        timeout)
            [[ "$1" == --kill-after=10s && "${3##*/}" == rclone ]]
            case "$4" in
                copyto) [[ "$2" == 1800 ]] ;;
                lsjson|delete) [[ "$2" == 120 ]] ;;
                *) return 99 ;;
            esac
            shift 2
            exec "$@"
            ;;
        rclone)
            printf 'r2 %s\n' "$1" >> "$FIXTURE/calls"
            case "$1" in
                copyto)
                    [[ "$3" == "$EXPECTED_REMOTE/"*.sql.gz.age ]]
                    [[ "$(head -c 21 "$2")" == 'age-encryption.org/v1' ]]
                    [[ "$MODE" != r2-fail || "$3" != */cretas_prod_db_* ]] || mock_error 'R2 copy connection refused' || return 124
                    cp "$2" "$FIXTURE/r2/${3#*:}"
                    ;;
                lsjson)
                    [[ "$2" == --stat && "$3" == "$EXPECTED_REMOTE/"*.sql.gz.age ]]
                    [[ "$MODE" != stat-fail || "$3" != */cretas_prod_db_* ]] || mock_error 'R2 stat connection refused' || return 1
                    local size
                    size=$(stat -c %s "$FIXTURE/r2/${3#*:}")
                    if [[ "$MODE" == size-mismatch && "$3" == */cretas_prod_db_* ]]; then
                        size=$((size+1))
                    fi
                    printf '{"IsDir":false,"Size":%s}\n' "$size"
                    ;;
                delete)
                    [[ "$#" == 4 && "$3 $4" == '--min-age 7d' ]]
                    [[ "$MODE" != retention-fail ]] || mock_error 'R2 retention connection refused' || return 1
                    find "$FIXTURE/r2/${2#*:}" -type f -mmin +10079 -delete
                    ;;
                *) return 99 ;;
            esac
            ;;
    esac
}

if [[ "${0##*/}" != test-backup-db.sh ]]; then
    mock_command "$@"
    exit
fi

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
backup_script=${1:-"$root/scripts/ops/backup-db.sh"}
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
mkdir "$scratch/bin"
for mock in sudo age ossutil64 timeout; do
    cp "$0" "$scratch/bin/$mock"
    chmod +x "$scratch/bin/$mock"
done
printf '%s\n' 'sudo() { "$FIXTURE_COMMANDS/sudo" "$@"; }' \
    'ossutil64() { "$FIXTURE_COMMANDS/ossutil64" "$@"; }' \
    'timeout() { "$FIXTURE_COMMANDS/timeout" "$@"; }' > "$scratch/cron-mocks.sh"
if env -i PATH=/usr/bin:/bin bash -c 'type -P rclone || type -P ossutil64' >/dev/null; then
    printf '%s\n' 'Fixture requires /usr/bin:/bin without rclone or ossutil64' >&2
    exit 2
fi

fail() {
    printf 'FAIL %s: %s\n' "$MODE" "$1" >&2
    cat "$FIXTURE/output" "$FIXTURE/calls" >&2
    exit 1
}

run_case() {
    local MODE="$1" expected_status="$2" expected_summary="$3"
    local enabled=${4:-1} remote=${5:-} rc=0
    local FIXTURE="$scratch/$MODE"
    local mock_path="$scratch/bin" local_bin="$FIXTURE/usr/local/bin"
    local shell_env=()
    local EXPECTED_REMOTE=${remote%/}
    EXPECTED_REMOTE=${EXPECTED_REMOTE:-r2:cretas/db-backups/cretas-prod}
    local prefix="$FIXTURE/r2/${EXPECTED_REMOTE#*:}"
    local sibling="$FIXTURE/r2/${EXPECTED_REMOTE#*:}-other"
    mkdir -p "$prefix" "$sibling" "$FIXTURE/oss" "$FIXTURE/local" "$local_bin" "$FIXTURE/bin"
    case "$MODE" in
        cron-path)
            install "$0" "$local_bin/rclone"
            install "$0" "$local_bin/ossutil64"
            # Keep PATH exact and supply only the other commands through the shell fixture.
            mock_path=""
            shell_env=(BASH_ENV="$scratch/cron-mocks.sh" FIXTURE_COMMANDS="$scratch/bin")
            ;;
        missing-rclone) ;;
        *) install "$0" "$FIXTURE/bin/rclone" ;;
    esac
    if [[ "$MODE" == missing-oss ]]; then
        cp "$scratch/bin/sudo" "$scratch/bin/timeout" "$FIXTURE/bin/"
        mock_path="$FIXTURE/bin"
    elif [[ "$MODE" != cron-path && "$MODE" != missing-rclone ]]; then
        mock_path="$FIXTURE/bin:$mock_path"
    fi
    touch -d '8 days ago' "$prefix/old.age" "$sibling/old.age" "$FIXTURE/local/old.sql.gz"
    touch "$prefix/recent.age" "$FIXTURE/calls"
    printf '%s\n' age1testfixture > "$FIXTURE/recipient"
    if [[ "$MODE" == encryption-fail ]]; then
        rm "$FIXTURE/recipient"
    fi
    env -i PATH="${mock_path:+$mock_path:}/usr/bin:/bin" "${shell_env[@]}" HOME="$FIXTURE" MODE="$MODE" FIXTURE="$FIXTURE" \
        EXPECTED_REMOTE="$EXPECTED_REMOTE" BACKUP_DIR="$FIXTURE/local" BACKUP_LOCAL_BIN_DIR="$local_bin" \
        AGE_BIN="$scratch/bin/age" AGE_RECIPIENT_FILE="$FIXTURE/recipient" \
        R2_ENABLED="$enabled" R2_REMOTE="$remote" bash "$backup_script" > "$FIXTURE/output" 2>&1 || rc=$?

    [[ "$rc" == "$expected_status" ]] || fail "expected exit $expected_status, got $rc"
    grep -Fq "Offsite summary: $expected_summary" "$FIXTURE/output" || fail 'wrong summary'
    shopt -s nullglob
    local encrypted=("$FIXTURE/local/"*.age) local_dumps=("$FIXTURE/local/"*.sql.gz)
    [[ "${#encrypted[@]}" == 0 && "${#local_dumps[@]}" == 3 ]] || fail 'local cleanup or dump count'
    [[ ! -e "$FIXTURE/local/old.sql.gz" ]] || fail 'local retention skipped'
    [[ -e "$prefix/recent.age" && -e "$sibling/old.age" ]] || fail 'retention escaped its age or prefix filter'
    if [[ "$MODE" == disabled || "$MODE" == invalid-* || "$MODE" == encryption-fail || "$MODE" == missing-rclone ]]; then
        if grep -q '^r2 ' "$FIXTURE/calls"; then
            fail 'unexpected rclone invocation'
        fi
        [[ -e "$prefix/old.age" ]] || fail 'unexpected deletion'
    else
        [[ "$(grep -c '^r2 copyto$' "$FIXTURE/calls")" == 2 ]] || fail 'both R2 copies must be attempted'
        if [[ "$MODE" == missing-oss ]]; then
            if grep -q '^oss ' "$FIXTURE/calls"; then fail 'unexpected ossutil64 invocation'; fi
        else
            [[ "$(grep -c '^oss cp$' "$FIXTURE/calls")" == 2 ]] || fail 'both OSS copies must be attempted'
        fi
        [[ "$(sed -n '/^r2 /,$p' "$FIXTURE/calls")" != *'oss '* ]] || fail 'OSS must complete before R2'
        if [[ "$MODE" == retention-fail ]]; then
            [[ -e "$prefix/old.age" ]] || fail 'failed retention removed object'
        else
            [[ ! -e "$prefix/old.age" ]] || fail 'old object inside backup prefix survived'
        fi
    fi
    if [[ "$MODE" == both-ok || "$MODE" == override || "$MODE" == cron-path ]]; then
        local oss_files=("$FIXTURE/oss/"*.age) r2_files=("$prefix/"*.sql.gz.age) file
        [[ "${#oss_files[@]}" == 2 && "${#r2_files[@]}" == 2 ]] || fail 'wrong object count'
        [[ "$(grep -c '^age$' "$FIXTURE/calls")" == 2 ]] || fail 'each backup must be encrypted once'
        for file in "${oss_files[@]}"; do
            cmp -s "$file" "$prefix/${file##*/}" || fail 'OSS and R2 received different ciphertext'
        done
    fi
    local diagnostic
    case "$MODE" in
        missing-rclone) grep -Fq 'R2 FAILED (rclone not found in PATH=' "$FIXTURE/output" || fail 'missing rclone diagnostic' ;;
        missing-oss) grep -Fq 'OSS FAILED (ossutil64 not found in PATH=' "$FIXTURE/output" || fail 'missing ossutil64 diagnostic' ;;
        oss-fail|r2-fail|stat-fail|retention-fail)
            case "$MODE" in
                oss-fail) grep -Fq 'offsite stderr: OSS copy connection refused' "$FIXTURE/output" ;;
                r2-fail) grep -Fq 'offsite stderr: R2 copy connection refused' "$FIXTURE/output" ;;
                stat-fail) grep -Fq 'offsite stderr: OSS stat connection refused' "$FIXTURE/output" &&
                    grep -Fq 'offsite stderr: R2 stat connection refused' "$FIXTURE/output" ;;
                retention-fail) grep -Fq 'offsite stderr: R2 retention connection refused' "$FIXTURE/output" ;;
            esac || fail 'missing actionable stderr'
            grep -Fq 'request failed at [redacted URL]' "$FIXTURE/output" || fail 'request URL was not redacted'
            for diagnostic in 'fixture-redact' 'older diagnostic outside the stderr tail'; do
                if grep -Fq "$diagnostic" "$FIXTURE/output"; then fail 'unfiltered stderr'; fi
            done
            ;;
    esac
    printf 'READING: backup-db %s PASS (exit=%s)\n' "$MODE" "$rc"
    case "$MODE" in
        cron-path) grep -F 'Offsite summary:' "$FIXTURE/output" ;;
        missing-rclone) grep -F 'rclone not found in PATH=' "$FIXTURE/output" ;;
        missing-oss) grep -F 'ossutil64 not found in PATH=' "$FIXTURE/output" ;;
    esac
}

run_case both-ok        0 'oss_uploaded=2 oss_failed=0 r2_uploaded=2 r2_failed=0 oss_retention_failed=0 r2_retention_failed=0'
run_case cron-path      0 'oss_uploaded=2 oss_failed=0 r2_uploaded=2 r2_failed=0 oss_retention_failed=0 r2_retention_failed=0'
run_case missing-rclone 1 'oss_uploaded=2 oss_failed=0 r2_uploaded=0 r2_failed=2 oss_retention_failed=0 r2_retention_failed=0'
run_case missing-oss    1 'oss_uploaded=0 oss_failed=2 r2_uploaded=2 r2_failed=0 oss_retention_failed=0 r2_retention_failed=0'
run_case r2-fail        1 'oss_uploaded=2 oss_failed=0 r2_uploaded=1 r2_failed=1'
run_case stat-fail      1 'oss_uploaded=1 oss_failed=1 r2_uploaded=1 r2_failed=1 oss_retention_failed=0 r2_retention_failed=0'
run_case size-mismatch  1 'oss_uploaded=2 oss_failed=0 r2_uploaded=1 r2_failed=1'
run_case disabled       0 'oss_uploaded=2 oss_failed=0 r2_uploaded=0 r2_failed=0' 0
run_case override       0 'oss_uploaded=2 oss_failed=0 r2_uploaded=2 r2_failed=0' 1 'r2:another/custom/cretas-prod/'
run_case invalid-bucket 1 'oss_uploaded=2 oss_failed=0 r2_uploaded=0 r2_failed=2' 1 'r2:cretas/'
run_case invalid-parent 1 'oss_uploaded=2 oss_failed=0 r2_uploaded=0 r2_failed=2' 1 'r2:cretas/db-backups'
run_case oss-fail       1 'oss_uploaded=1 oss_failed=1 r2_uploaded=2 r2_failed=0'
run_case retention-fail 1 'oss_uploaded=2 oss_failed=0 r2_uploaded=2 r2_failed=0 oss_retention_failed=0 r2_retention_failed=1'
run_case encryption-fail 1 'oss_uploaded=0 oss_failed=2 r2_uploaded=0 r2_failed=2'
