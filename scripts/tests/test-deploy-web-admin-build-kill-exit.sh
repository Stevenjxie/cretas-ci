#!/usr/bin/env bash
# 2026-12-11 regression: a killed / failed `npm ci` or `npm run build` in the
# fallback-build path of deploy-web-admin.sh must make the script exit nonzero
# with an [ERROR] line, and a zero exit must never happen on a real deploy
# without WEB_HASH_FOUR_WAY=pass -- no false green.
set -euo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
DEPLOY_SCRIPT="$ROOT_DIR/scripts/deploy/deploy-web-admin.sh"
WEB_MANIFEST_SCRIPT="$ROOT_DIR/scripts/deploy/release-web-manifest.sh"
TMP_ROOT=$(mktemp -d)
trap 'rm -rf "$TMP_ROOT"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

make_fixture() {
    local fixture=$1 tool
    mkdir -p "$fixture/scripts/deploy" "$fixture/scripts/lib" "$fixture/web-admin" "$fixture/mock-bin"
    cp "$DEPLOY_SCRIPT" "$fixture/scripts/deploy/deploy-web-admin.sh"
    cp "$WEB_MANIFEST_SCRIPT" "$fixture/scripts/deploy/release-web-manifest.sh"
    cat > "$fixture/scripts/lib/deploy-common.sh" <<'COMMON'
check_git_sync() { :; }
acquire_deploy_lock() { return 0; }
release_deploy_lock() { return 0; }
COMMON
    printf '{"name":"fixture","lockfileVersion":3,"packages":{}}\n' > "$fixture/web-admin/package-lock.json"
    cat > "$fixture/mock-bin/npm" <<'MOCK_NPM'
#!/usr/bin/env bash
if [ "${1:-}" = "--version" ]; then printf '10.0.0\n'; exit 0; fi
if [ "${1:-}" = "ci" ]; then
    case "${MOCK_NPM_CI_MODE:-ok}" in
        kill) kill -9 $$ ;;
        exit137) exit 137 ;;
    esac
    mkdir -p node_modules/.bin
    printf '#!/usr/bin/env bash\n' > node_modules/.bin/vite
    chmod +x node_modules/.bin/vite
    exit 0
fi
if [ "${1:-}" = "run" ] && [ "${2:-}" = "build" ]; then
    case "${MOCK_NPM_BUILD_MODE:-ok}" in
        kill) kill -9 $$ ;;
        # operator sends SIGTERM to the deploy script itself while the build runs
        term-script) kill -TERM $PPID; sleep 20; exit 0 ;;
        exit137) exit 137 ;;
        exit1) exit 1 ;;
        # operator killed vite: npm reports success but produced nothing
        silent-empty) exit 0 ;;
    esac
    mkdir -p dist/assets
    printf '<script type="module" src="/assets/index-test.js"></script>\n' > dist/index.html
    printf 'test\n' > dist/assets/index-test.js
    exit 0
fi
exit 99
MOCK_NPM
    chmod +x "$fixture/mock-bin/npm"
    # ssh/scp/curl must never be reached in the failure scenarios; trap loudly.
    for tool in ssh scp curl; do
        printf '#!/usr/bin/env bash\necho "NETWORK_TOOL_CALLED %s" >> "%s/network.log"\nexit 1\n' "$tool" "$fixture" > "$fixture/mock-bin/$tool"
        chmod +x "$fixture/mock-bin/$tool"
    done
    printf 'web-admin/dist\nweb-admin/node_modules\ncache\n*.log\n' > "$fixture/.gitignore"
    git -C "$fixture" init -q -b main
    git -C "$fixture" config user.email fixture@example.com
    git -C "$fixture" config user.name Fixture
    git -C "$fixture" add .
    git -C "$fixture" commit -qm fixture
    git -C "$fixture" update-ref refs/remotes/origin/main HEAD
}

# run_case <name> <deploy args...>; MOCK_* env passes through. Sets CASE_RC/CASE_LOG/CASE_DIR.
run_case() {
    local name=$1
    shift
    CASE_DIR="$TMP_ROOT/$name"
    make_fixture "$CASE_DIR"
    CASE_LOG="$CASE_DIR/output.log"
    set +e
    (
        cd "$CASE_DIR"
        PATH="$CASE_DIR/mock-bin:$PATH" \
            CRETAS_WEB_CACHE_DIR="$CASE_DIR/cache" \
            CRETAS_WEB_DEPLOY_REPORT_PATH="$CASE_DIR/report.json" \
            timeout 300 bash scripts/deploy/deploy-web-admin.sh "$@"
    ) > "$CASE_LOG" 2>&1
    CASE_RC=$?
    set -e
}

assert_failed_cleanly() {
    local name=$1
    [[ "$CASE_RC" -ne 0 ]] || { cat "$CASE_LOG" >&2; fail "$name: exited 0 after a failed/killed step (false green)"; }
    grep -Fq '[ERROR]' "$CASE_LOG" || { cat "$CASE_LOG" >&2; fail "$name: nonzero exit but no [ERROR] line"; }
    if grep -Fq 'WEB_HASH_FOUR_WAY=pass' "$CASE_LOG"; then fail "$name: four-way pass printed"; fi
    [[ ! -e "$CASE_DIR/network.log" ]] || fail "$name: reached upload/network step after failure"
}

for mode in kill exit137 term-script silent-empty; do
    ( export MOCK_NPM_BUILD_MODE=$mode; run_case "build-$mode" --env test; assert_failed_cleanly "build-$mode" )
done
for mode in kill exit137; do
    ( export MOCK_NPM_CI_MODE=$mode; run_case "ci-$mode" --env test; assert_failed_cleanly "ci-$mode" )
done

# Positive control: a healthy --dry-run (never uploads) still exits 0.
run_case healthy-dry --env test --dry-run
[[ "$CASE_RC" -eq 0 ]] || { cat "$CASE_LOG" >&2; fail "healthy dry-run must still exit 0"; }

# Exit-0 guard: a prod run where every network tool "succeeds" silently (so the
# script walks the whole path) but never prints WEB_HASH_FOUR_WAY=pass must not
# exit 0.
GUARD_DIR="$TMP_ROOT/guard"
make_fixture "$GUARD_DIR"
for tool in ssh scp curl; do
    printf '#!/usr/bin/env bash\nexit 0\n' > "$GUARD_DIR/mock-bin/$tool"
done
set +e
(
    cd "$GUARD_DIR"
    PATH="$GUARD_DIR/mock-bin:$PATH" CRETAS_WEB_CACHE_DIR="$GUARD_DIR/cache" \
        CRETAS_WEB_DEPLOY_REPORT_PATH="$GUARD_DIR/report.json" \
        timeout 300 bash scripts/deploy/deploy-web-admin.sh --env prod --confirm-prod YES-PROD
) > "$GUARD_DIR/output.log" 2>&1
guard_rc=$?
set -e
if grep -Fq 'WEB_HASH_FOUR_WAY=pass' "$GUARD_DIR/output.log"; then
    fail "guard fixture unexpectedly passed four-way (stubs must not match)"
fi
[[ "$guard_rc" -ne 0 ]] || { cat "$GUARD_DIR/output.log" >&2; fail "prod exit 0 without WEB_HASH_FOUR_WAY=pass"; }

echo "PASS: killed/failed npm ci/build never yields exit 0; prod exit 0 requires WEB_HASH_FOUR_WAY=pass"
