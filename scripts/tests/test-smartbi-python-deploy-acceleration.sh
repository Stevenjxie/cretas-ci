#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DEPLOY_SCRIPT="$ROOT/scripts/deploy/deploy-smartbi-python.sh"
REQUIREMENTS="$ROOT/backend/python/requirements.txt"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

# Restaurant removal contract: deleted ops entrypoints must not silently return,
# while the shared registry probe remains a deployed cron consumer.
for removed in \
    scripts/cron/restaurant-ai-eval.sh \
    scripts/cron/refresh-demo-rest.sh \
    scripts/cron/replay-equivalence-daily.sh \
    scripts/cron/flywheel-promotion-staleness-daily.sh \
    scripts/cron/daily-close-push.sh \
    scripts/ops/run-finance-etl-daily.sh \
    scripts/tools/convert_restaurant_csv_to_xlsx.py \
    scripts/customer-audit-e2e-2026-05-14-gml/run-restaurant-extras.mjs \
    scripts/parity-gate/audit-restaurant-schema.sql \
    scripts/parity-gate/record-restaurant-goldens.sh; do
    [ ! -e "$ROOT/$removed" ] || fail "deleted restaurant entrypoint still exists: $removed"
done
grep -Fq 'probe-llm-registry.sh' "$DEPLOY_SCRIPT" \
    || fail "shared LLM registry probe is no longer in deployment checks"
if grep -Eiq 'restaurant-ai-eval|refresh-demo-rest|run-finance-etl|record-restaurant-goldens' "$DEPLOY_SCRIPT"; then
    fail "deployment script still references deleted restaurant entrypoint"
fi

grep -Fq "<<'ENDSSH'" "$DEPLOY_SCRIPT" || fail "remote dependency heredoc must be quoted"
grep -Fq 'requirements_sha256=' "$DEPLOY_SCRIPT" || fail "requirements hash missing"
grep -Fq 'installed_sha256=' "$DEPLOY_SCRIPT" || fail "venv state hash missing"
grep -Fq 'pip check' "$DEPLOY_SCRIPT" || fail "pip consistency check missing"
grep -Fq 'python3.11' "$DEPLOY_SCRIPT" || fail "Python 3.11 runtime contract missing"
grep -Fq 'venv-current' "$DEPLOY_SCRIPT" || fail "atomic runtime selector missing"
grep -Fq 'rollback_prod_runtime' "$DEPLOY_SCRIPT" || fail "production runtime rollback missing"
grep -Fq 'restore_python_runtime_units' "$DEPLOY_SCRIPT" \
    || fail "runtime unit rollback is missing"
grep -Fq 'rollback_dir="$bundle/rollback"' "$DEPLOY_SCRIPT" \
    || fail "SHA-scoped runtime unit snapshot is missing"
grep -Fq '"postgres":"connected"' "$DEPLOY_SCRIPT" \
    || fail "semantic PostgreSQL health gate is missing"
grep -Fq '"model_available":true' "$DEPLOY_SCRIPT" \
    || fail "post-restart classifier health gate is missing"
grep -Fq '/api/classifier/health' "$DEPLOY_SCRIPT" \
    || fail "classifier middleware route smoke missing"
grep -Fq 'https://mirrors.aliyun.com/pypi/simple' "$DEPLOY_SCRIPT" \
    || fail "approved production PyPI mirror missing"
grep -Fq -- '--extra-index-url https://download.pytorch.org/whl/cpu' "$REQUIREMENTS" \
    || fail "official PyTorch CPU wheel index missing"
grep -Fq 'fastapi==0.124.4' "$REQUIREMENTS" \
    || fail "production-proven FastAPI version is not pinned"
grep -Fq 'starlette==0.44.0' "$REQUIREMENTS" \
    || fail "production-proven Starlette version is not pinned"
grep -Fq 'torch==2.4.1+cpu ; python_version >= "3.8"' "$REQUIREMENTS" \
    || fail "Python 3.11 CPU Torch contract missing"
for runtime_file in \
    "$ROOT/scripts/systemd/cretas-python.service" \
    "$ROOT/scripts/systemd/cretas-gold-etl-refresh.service" \
    "$ROOT/scripts/systemd/cretas-gold-etl-refresh.service.d/python-runtime.conf" \
    "$ROOT/scripts/systemd/cretas-corpus-refresh.service.d/python-runtime.conf" \
    "$ROOT/scripts/cron/probe-llm-registry.sh"; do
    grep -Fq 'venv-current' "$runtime_file" \
        || fail "runtime consumer is not pinned to venv-current: $runtime_file"
done
for postgres_environment in \
    'Environment=POSTGRES_DB=smartbi_prod_db' \
    'Environment=POSTGRES_ENABLED=true' \
    'Environment=POSTGRES_HOST=localhost' \
    'Environment=POSTGRES_PORT=5432' \
    'Environment=POSTGRES_USER=smartbi_user'; do
    grep -Fq "$postgres_environment" "$ROOT/scripts/systemd/cretas-python.service" \
        || fail "main Python unit lost PostgreSQL runtime contract: $postgres_environment"
done

# Run the deployer's actual upload, install and restore functions against a local fake host.
(
    PROJECT_ROOT="$ROOT"
    SERVER=fake-host
    SYSTEMD_ROOT="$TMP_DIR/systemd"
    REMOTE_SYSTEMD_RELEASE="$TMP_DIR/release-systemd/0123456789abcdef0123456789abcdef01234567"
    timer=cretas-gold-etl-refresh.timer
    installed_timer="$SYSTEMD_ROOT/$timer"
    reloaded_timer="$TMP_DIR/reloaded.timer"
    mkdir -p "$SYSTEMD_ROOT"
    sed '/^OnCalendar=\*-\*-\* 08:20:00$/d' "$ROOT/scripts/systemd/$timer" > "$installed_timer"
    cp "$installed_timer" "$TMP_DIR/original.timer"
    if cmp -s "$installed_timer" "$ROOT/scripts/systemd/$timer"; then
        fail "the old Gold ETL timer fixture must differ from the candidate"
    fi

    ssh() {
        [ "$1" = "$SERVER" ] || fail "unexpected host: $1"
        shift
        local body="$TMP_DIR/remote-systemd.sh"
        sed -e "s|/www/wwwroot/cretas/code/.release-systemd|$TMP_DIR/release-systemd|g" \
            -e "s|/etc/systemd/system|$SYSTEMD_ROOT|g" > "$body"
        bash -c 'source "$1" "${@:5}"' _ "$body" "$@"
    }
    rsync() {
        [ "$#" -eq 4 ] && [[ "$4" == "$SERVER:$REMOTE_SYSTEMD_BUNDLE/"* ]] \
            || fail "unexpected Gold ETL bundle upload: $*"
        if [ "${FAILED_UPLOAD:-}" = "${4#"$SERVER:$REMOTE_SYSTEMD_BUNDLE/"}" ]; then
            return 23
        fi
        cp "$3" "${4#*:}"
    }
    systemd-analyze() { [ "$1" = verify ] && [ -f "$2" ] && [ -f "$3" ]; }
    systemctl() {
        case "$1" in
            daemon-reload)
                if [ -f "$installed_timer" ]; then
                    cp "$installed_timer" "$reloaded_timer"
                else
                    rm -f -- "$reloaded_timer"
                fi
                ;;
            is-enabled|is-active)
                [ "$2" = --quiet ] && [ "$3" = "$timer" ] \
                    || fail "unexpected timer state request: $*"
                [ "${UNAVAILABLE_TIMER_STATE:-}" != "$1" ]
                ;;
            show)
                if [ "$2" = "$timer" ]; then
                    [ "$3" = -p ] && [ "$4" = TimersCalendar ] && [ "$5" = --value ] \
                        || fail "unexpected timer property request: $*"
                    local schedules
                    schedules="$(sed -n 's/^OnCalendar=/{ OnCalendar=/p' "$reloaded_timer")"
                    if [ "${DROP_MORNING_SCHEDULE:-0}" = 1 ]; then
                        schedules="$(sed '/08:20:00$/d' <<<"$schedules")"
                    fi
                    sed 's/$/ ; next_elapse=n\/a }/' <<<"$schedules"
                else
                    printf '%s\n' '/venv-current/bin/python'
                fi
                ;;
            *) fail "unexpected systemctl call: $*" ;;
        esac
    }
    export timer installed_timer reloaded_timer
    export -f systemd-analyze systemctl fail

    awk '/^(sync|restore)_python_runtime_units\(\) \{/ { capture=1 }
         capture { print }
         capture && /^RUNTIME_(INSTALL|RESTORE)$/ { getline; print; capture=0 }' \
        "$DEPLOY_SCRIPT" > "$TMP_DIR/runtime-functions.sh"
    source "$TMP_DIR/runtime-functions.sh"
    log() { :; }

    sync_python_runtime_units
    cmp "$ROOT/scripts/systemd/$timer" "$reloaded_timer" \
        || fail "daemon-reload did not receive the candidate Gold ETL timer"
    restore_python_runtime_units
    cmp "$TMP_DIR/original.timer" "$reloaded_timer" \
        || fail "rollback did not reload the original Gold ETL timer"

    for FAILED_UPLOAD in cretas-python.service "$timer" \
        cretas-gold-etl-refresh.service.d/python-runtime.conf \
        cretas-corpus-refresh.service.d/python-runtime.conf; do
        if sync_python_runtime_units; then
            fail "deployment ignored failed upload: $FAILED_UPLOAD"
        else
            [ "$?" -eq 23 ] || fail "deployment lost the upload exit status: $FAILED_UPLOAD"
        fi
        [ ! -e "$REMOTE_SYSTEMD_BUNDLE/rollback" ] \
            || fail "deployment entered install after failed upload: $FAILED_UPLOAD"
        cmp "$TMP_DIR/original.timer" "$reloaded_timer"
    done
    unset FAILED_UPLOAD

    export UNAVAILABLE_TIMER_STATE
    for UNAVAILABLE_TIMER_STATE in is-enabled is-active; do
        if sync_python_runtime_units > "$TMP_DIR/timer-state-failure.log" 2>&1; then
            fail "deployment accepted failed timer check: $UNAVAILABLE_TIMER_STATE"
        fi
        grep -Fq 'must be enabled and active after reload' "$TMP_DIR/timer-state-failure.log"
        restore_python_runtime_units
        cmp "$TMP_DIR/original.timer" "$reloaded_timer"
    done
    unset UNAVAILABLE_TIMER_STATE

    export DROP_MORNING_SCHEDULE=1
    if sync_python_runtime_units > "$TMP_DIR/timer-reload-failure.log" 2>&1; then
        fail "deployment accepted a missing 08:20 calendar after reload"
    fi
    grep -Fq 'did not load calendar schedule: *-*-* 08:20:00' "$TMP_DIR/timer-reload-failure.log" \
        || fail "deployment did not report the missing calendar"
    unset DROP_MORNING_SCHEDULE
    restore_python_runtime_units
    cmp "$TMP_DIR/original.timer" "$reloaded_timer" \
        || fail "failed timer verification did not restore the original schedule"

    # A failed redeploy of a successful release must keep the already deployed timer.
    sync_python_runtime_units
    sync_python_runtime_units
    restore_python_runtime_units
    cmp "$ROOT/scripts/systemd/$timer" "$reloaded_timer" \
        || fail "same-release retry rolled back an earlier successful timer install"

    # A host without a prior active timer must fail and roll back to its previous state.
    rm -- "$installed_timer"
    export UNAVAILABLE_TIMER_STATE=is-active
    if sync_python_runtime_units > "$TMP_DIR/timer-absent-failure.log" 2>&1; then
        fail "deployment accepted a timer that was never started"
    fi
    grep -Fq 'must be enabled and active after reload' "$TMP_DIR/timer-absent-failure.log"
    restore_python_runtime_units
    [ ! -e "$installed_timer" ] && [ ! -e "$reloaded_timer" ] \
        || fail "rollback left behind a timer that was absent before deploy"
    echo "PASS: Gold ETL timer upload, activation, calendars and rollback"
)

REMOTE_BODY="$TMP_DIR/remote-dependencies.sh"
awk '/<<'\''ENDSSH'\''/ { capture=1; next } capture && /^ENDSSH$/ { exit } capture { print }' \
    "$DEPLOY_SCRIPT" > "$REMOTE_BODY"
chmod +x "$REMOTE_BODY"

REMOTE_DIR="$TMP_DIR/remote"
FAKE_BIN="$TMP_DIR/bin"
MOCK_STATE="$TMP_DIR/installed.txt"
MOCK_LOG="$TMP_DIR/pip.log"
mkdir -p "$REMOTE_DIR" "$FAKE_BIN"

cat > "$FAKE_BIN/python3.11" <<'FAKEPY'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1:-}" == "--version" ]]; then
    echo "Python 3.11.13"
elif [[ "${1:-}" == "-m" && "${2:-}" == "venv" ]]; then
    mkdir -p "$3/bin"
    cp "$0" "$3/bin/python"
    chmod +x "$3/bin/python"
elif [[ "${1:-}" == "-m" && "${2:-}" == "pip" && "${3:-}" == "freeze" ]]; then
    if [[ -f "$MOCK_STATE" ]]; then cat "$MOCK_STATE"; fi
elif [[ "${1:-}" == "-m" && "${2:-}" == "pip" && "${3:-}" == "--version" ]]; then
    echo "pip 24.0 from mock"
elif [[ "${1:-}" == "-m" && "${2:-}" == "pip" && "${3:-}" == "check" ]]; then
    echo "No broken requirements found."
elif [[ "${1:-}" == "-m" && "${2:-}" == "pip" && "${3:-}" == "install" ]]; then
    printf '%s\n' "$*" >> "$MOCK_LOG"
    if [[ " $* " == *" -r requirements.txt "* ]]; then
        printf 'cryptography==42.0.0\n' > "$MOCK_STATE"
    fi
elif [[ "${1:-}" == "-c" && "${2:-}" == *"platform.python_implementation"* ]]; then
    echo "CPython-3.11.13-mock-venv"
elif [[ "${1:-}" == "-c" && "${2:-}" == *"/api/classifier/health"* ]]; then
    if [[ "${MOCK_CLASSIFIER_FAIL:-0}" == "1" ]]; then
        echo "mock classifier middleware failure" >&2
        exit 17
    fi
    echo "mock classifier route OK"
elif [[ "${1:-}" == "-c" && "${2:-}" == *"import main"* ]]; then
    echo "mock import OK"
elif [[ "${1:-}" == "-c" && "${2:-}" == *"import torch"* ]]; then
    echo "mock torch CPU OK"
else
    echo "unexpected fake python invocation: $*" >&2
    exit 9
fi
FAKEPY
chmod +x "$FAKE_BIN/python3.11"

cat > "$REMOTE_DIR/requirements.txt" <<'REQ'
cryptography>=42 ; python_version < "4" # `touch SHOULD_NOT_EXIST`
REQ
touch "$REMOTE_DIR/.env.example"
export PATH="$FAKE_BIN:$PATH" MOCK_STATE MOCK_LOG

FIRST_OUTPUT="$(bash "$REMOTE_BODY" "$REMOTE_DIR" python3.11 venv311 https://mirrors.aliyun.com/pypi/simple)"
grep -Fq '[Dependencies] cache miss' <<< "$FIRST_OUTPUT" || fail "first run should miss"
[[ -f "$REMOTE_DIR/.deploy-requirements-manifest.venv311" ]] || fail "versioned manifest not written"
[[ ! -e "$REMOTE_DIR/SHOULD_NOT_EXIST" && ! -e "$ROOT/SHOULD_NOT_EXIST" ]] || fail "requirement line executed"
FIRST_INSTALLS="$(wc -l < "$MOCK_LOG" | tr -d ' ')"
[[ "$FIRST_INSTALLS" == "2" ]] || fail "first run should run two pip install commands"

SECOND_OUTPUT="$(bash "$REMOTE_BODY" "$REMOTE_DIR" python3.11 venv311 https://mirrors.aliyun.com/pypi/simple)"
grep -Fq '[Dependencies] cache hit - skipping pip install' <<< "$SECOND_OUTPUT" || fail "second run should hit"
SECOND_INSTALLS="$(wc -l < "$MOCK_LOG" | tr -d ' ')"
[[ "$SECOND_INSTALLS" == "$FIRST_INSTALLS" ]] || fail "cache hit ran pip install"

set +e
MOCK_CLASSIFIER_FAIL=1 bash "$REMOTE_BODY" \
    "$REMOTE_DIR" python3.11 venv311 https://mirrors.aliyun.com/pypi/simple \
    > "$TMP_DIR/classifier-failure.log" 2>&1
classifier_status=$?
set -e
[[ "$classifier_status" -ne 0 ]] || fail "classifier route regression did not abort deploy"
grep -Fq 'classifier route smoke FAILED' "$TMP_DIR/classifier-failure.log" \
    || fail "classifier route failure was not reported"

printf 'cryptography==41.0.0\n' > "$MOCK_STATE"
THIRD_OUTPUT="$(bash "$REMOTE_BODY" "$REMOTE_DIR" python3.11 venv311 https://mirrors.aliyun.com/pypi/simple)"
grep -Fq 'cache miss - running pip install (venv package state changed)' <<< "$THIRD_OUTPUT" || fail "tampered venv should miss"
THIRD_INSTALLS="$(wc -l < "$MOCK_LOG" | tr -d ' ')"
[[ "$THIRD_INSTALLS" == "4" ]] || fail "tampered venv should reinstall"

printf '\nhttpx==0.27.0\n' >> "$REMOTE_DIR/requirements.txt"
FOURTH_OUTPUT="$(bash "$REMOTE_BODY" "$REMOTE_DIR" python3.11 venv311 https://mirrors.aliyun.com/pypi/simple)"
grep -Fq 'cache miss - running pip install (requirements.txt content changed)' <<< "$FOURTH_OUTPUT" || fail "changed requirements should miss"
FOURTH_INSTALLS="$(wc -l < "$MOCK_LOG" | tr -d ' ')"
[[ "$FOURTH_INSTALLS" == "6" ]] || fail "changed requirements should reinstall"

RUNTIME_SWITCH_BODY="$TMP_DIR/runtime-switch.sh"
awk '/<<'\''RUNTIME_SWITCH'\''/ { capture=1; next } capture && /^RUNTIME_SWITCH$/ { exit } capture { print }' \
    "$DEPLOY_SCRIPT" > "$RUNTIME_SWITCH_BODY"
chmod +x "$RUNTIME_SWITCH_BODY"

case "$(uname -s)" in
    MINGW*|MSYS*)
        echo "SKIP: native symlink runtime test requires Linux"
        ;;
    *)
        RUNTIME_ROOT="$TMP_DIR/runtime"
        mkdir -p "$RUNTIME_ROOT/venv38/bin" "$RUNTIME_ROOT/venv311/bin"
        printf '#!/usr/bin/env bash\nexit 0\n' > "$RUNTIME_ROOT/venv38/bin/python"
        printf '#!/usr/bin/env bash\nexit 0\n' > "$RUNTIME_ROOT/venv311/bin/python"
        chmod +x "$RUNTIME_ROOT/venv38/bin/python" "$RUNTIME_ROOT/venv311/bin/python"

        bash "$RUNTIME_SWITCH_BODY" "$RUNTIME_ROOT" "$RUNTIME_ROOT/venv38"
        [[ "$(readlink -f "$RUNTIME_ROOT/venv-current")" == "$RUNTIME_ROOT/venv38" ]] \
            || fail "runtime selector did not seed the rollback venv"
        bash "$RUNTIME_SWITCH_BODY" "$RUNTIME_ROOT" "$RUNTIME_ROOT/venv311"
        [[ "$(readlink -f "$RUNTIME_ROOT/venv-current")" == "$RUNTIME_ROOT/venv311" ]] \
            || fail "runtime selector did not switch atomically to venv311"

        set +e
        bash "$RUNTIME_SWITCH_BODY" "$RUNTIME_ROOT" "$TMP_DIR/outside" >/dev/null 2>&1
        unsafe_status=$?
        set -e
        [[ "$unsafe_status" -ne 0 ]] || fail "runtime selector accepted an escaped target"

        rm -f "$RUNTIME_ROOT/venv-current"
        printf 'not a symlink\n' > "$RUNTIME_ROOT/venv-current"
        set +e
        bash "$RUNTIME_SWITCH_BODY" "$RUNTIME_ROOT" "$RUNTIME_ROOT/venv311" >/dev/null 2>&1
        nonsymlink_status=$?
        set -e
        [[ "$nonsymlink_status" -ne 0 ]] || fail "runtime selector replaced a non-symlink path"
        ;;
esac

echo "PASS: SmartBI Python dependency cache hit/miss and heredoc safety"
