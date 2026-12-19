#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
FASTLANE="$ROOT_DIR/scripts/deploy/publish-main-fastlane.sh"
TMP_ROOT=$(mktemp -d)
trap 'rm -rf "$TMP_ROOT"' EXIT

fail() {
    echo "FAIL: $*" >&2
    exit 1
}

create_fixture() {
    local name="$1"
    local remote="$TMP_ROOT/$name-remote.git"
    local repo="$TMP_ROOT/$name"

    git init --bare --quiet "$remote"
    git init --quiet -b main "$repo"
    git -C "$repo" config user.name "Fastlane Test"
    git -C "$repo" config user.email "fastlane@example.test"
    mkdir -p "$repo/scripts/deploy" "$repo/docs/dispatch" "$repo/web-admin/src" "$repo/.claude/tools"
    cp "$FASTLANE" "$repo/scripts/deploy/publish-main-fastlane.sh"
    cp "$ROOT_DIR/.claude/tools/merge-queue.sh" "$repo/.claude/tools/"
    cat > "$repo/scripts/deploy/release-preflight.sh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
git diff --check
echo "fixture preflight passed $*"
EOF
    chmod +x "$repo/scripts/deploy/"*.sh
    printf '# ACTIVE\n\n## In Flight\n\n- None.\n\n## Scope Locks\n\n- None.\n' \
        > "$repo/docs/dispatch/ACTIVE.md"
    printf 'base\n' > "$repo/web-admin/src/app.ts"
    git -C "$repo" add .
    git -C "$repo" commit --quiet -m base
    git -C "$repo" remote add origin "$remote"
    git -C "$repo" push --quiet -u origin main
    git -C "$repo" switch --quiet -c codex/fixture
    printf 'feature\n' >> "$repo/web-admin/src/app.ts"
    git -C "$repo" add web-admin/src/app.ts
    git -C "$repo" commit --quiet -m feature
    printf '%s\n' "$repo"
}

# 旧用例验的是闸 (确认串/脏树/ACTIVE/过期 base/高风险/CRLF), 发布动作用 direct 模式落到本地裸仓;
# PR 模式 (默认) 在文件末尾用假 gh 单独验。
run_fastlane() {
    local repo="$1"
    shift
    (cd "$repo" && FASTLANE_PUBLISH_MODE=direct bash scripts/deploy/publish-main-fastlane.sh "$@")
}

success_repo=$(create_fixture success)
success_base=$(git -C "$success_repo" rev-parse origin/main)
success_head=$(git -C "$success_repo" rev-parse HEAD)
run_fastlane "$success_repo" --base-sha "$success_base" --confirm YES-DIRECT-MAIN \
    > "$TMP_ROOT/success.log"
[[ "$(git --git-dir="$TMP_ROOT/success-remote.git" rev-parse main)" == "$success_head" ]] \
    || fail "valid fastlane did not fast-forward main"
grep -Fq "FASTLANE_PUBLISHED main=$success_head" "$TMP_ROOT/success.log" \
    || fail "success receipt missing"

confirm_repo=$(create_fixture confirm)
confirm_base=$(git -C "$confirm_repo" rev-parse origin/main)
if run_fastlane "$confirm_repo" --base-sha "$confirm_base" --confirm NO >/dev/null 2>&1; then
    fail "invalid confirmation was accepted"
fi

dirty_repo=$(create_fixture dirty)
dirty_base=$(git -C "$dirty_repo" rev-parse origin/main)
printf 'dirty\n' > "$dirty_repo/untracked.txt"
if run_fastlane "$dirty_repo" --base-sha "$dirty_base" --confirm YES-DIRECT-MAIN >/dev/null 2>&1; then
    fail "dirty worktree was accepted"
fi

active_repo=$(create_fixture active)
active_base=$(git -C "$active_repo" rev-parse origin/main)
perl -0pi -e 's/- None\./- `TASK` - `review`/' "$active_repo/docs/dispatch/ACTIVE.md"
git -C "$active_repo" add docs/dispatch/ACTIVE.md
git -C "$active_repo" commit --quiet -m "leave task active"
if run_fastlane "$active_repo" --base-sha "$active_base" --confirm YES-DIRECT-MAIN >/dev/null 2>&1; then
    fail "unfinished ACTIVE task was accepted"
fi

# Scoped ACTIVE gate. The real ledger permanently carries dozens of unrelated
# in-flight tasks from other sessions, so the unscoped gate rejects every
# non-docs publish no matter how clean your own batch is. --task-id narrows the
# check to the caller's own row.
scoped_repo=$(create_fixture scoped)
scoped_base=$(git -C "$scoped_repo" rev-parse origin/main)
scoped_head=$(git -C "$scoped_repo" rev-parse HEAD)
printf '# ACTIVE\n\n## In Flight\n\n- `OTHER-TASK-1` - `in-progress` - someone else\n- `OTHER-TASK-2` - `review` - someone else\n\n## Scope Locks\n\n- None.\n' \
    > "$scoped_repo/docs/dispatch/ACTIVE.md"
# The caller archives its own row in the same commit — that archive entry is
# what proves the scoped ID is real rather than a typo.
mkdir -p "$scoped_repo/docs/dispatch/archive"
printf '# archive\n\n- `MY-TASK-42` - done\n' > "$scoped_repo/docs/dispatch/archive/2026-07-29.md"
git -C "$scoped_repo" add docs/dispatch
git -C "$scoped_repo" commit --quiet -m "unrelated tasks in flight; mine archived"
scoped_head=$(git -C "$scoped_repo" rev-parse HEAD)
if run_fastlane "$scoped_repo" --base-sha "$scoped_base" --confirm YES-DIRECT-MAIN >/dev/null 2>&1; then
    fail "unscoped gate accepted a ledger with unfinished tasks"
fi
run_fastlane "$scoped_repo" --base-sha "$scoped_base" --confirm YES-DIRECT-MAIN \
    --task-id MY-TASK-42 > "$TMP_ROOT/scoped.log"
[[ "$(git --git-dir="$TMP_ROOT/scoped-remote.git" rev-parse main)" == "$scoped_head" ]] \
    || fail "--task-id did not publish while unrelated tasks were still in flight"

# A typo'd or unknown --task-id must not silently disable the gate. Scoping is
# "my own row is archived", so an ID the ledger has never heard of means the
# caller mistyped it, and accepting that would turn the gate into a no-op.
typo_repo=$(create_fixture typo)
typo_base=$(git -C "$typo_repo" rev-parse origin/main)
printf '# ACTIVE\n\n## In Flight\n\n- `OTHER-TASK-1` - `in-progress` - someone else\n\n## Scope Locks\n\n- None.\n' \
    > "$typo_repo/docs/dispatch/ACTIVE.md"
mkdir -p "$typo_repo/docs/dispatch/archive"
printf '# archive\n\n- `MY-TASK-42` - done\n' > "$typo_repo/docs/dispatch/archive/2026-07-29.md"
git -C "$typo_repo" add docs/dispatch
git -C "$typo_repo" commit --quiet -m "archive my task"
if run_fastlane "$typo_repo" --base-sha "$typo_base" --confirm YES-DIRECT-MAIN \
    --task-id MY-TASK-4 >/dev/null 2>&1; then
    fail "a --task-id unknown to the ledger silently bypassed the ACTIVE gate"
fi
# The correctly spelled, archived ID still publishes.
typo_head=$(git -C "$typo_repo" rev-parse HEAD)
run_fastlane "$typo_repo" --base-sha "$typo_base" --confirm YES-DIRECT-MAIN \
    --task-id MY-TASK-42 > "$TMP_ROOT/typo.log"
[[ "$(git --git-dir="$TMP_ROOT/typo-remote.git" rev-parse main)" == "$typo_head" ]] \
    || fail "an archived task ID was rejected"

# ...but the caller's OWN unfinished row must still block.
mine_repo=$(create_fixture mine)
mine_base=$(git -C "$mine_repo" rev-parse origin/main)
printf '# ACTIVE\n\n## In Flight\n\n- `OTHER-TASK-1` - `in-progress` - someone else\n- `MY-TASK-42` - `review` - mine\n\n## Scope Locks\n\n- None.\n' \
    > "$mine_repo/docs/dispatch/ACTIVE.md"
git -C "$mine_repo" add docs/dispatch/ACTIVE.md
git -C "$mine_repo" commit --quiet -m "my task still active"
if run_fastlane "$mine_repo" --base-sha "$mine_base" --confirm YES-DIRECT-MAIN \
    --task-id MY-TASK-42 >/dev/null 2>&1; then
    fail "--task-id accepted a publish while the caller's own task was unfinished"
fi

stale_repo=$(create_fixture stale)
stale_base=$(git -C "$stale_repo" rev-parse origin/main)
git -C "$stale_repo" push --quiet origin HEAD:refs/heads/concurrent-advance
git --git-dir="$TMP_ROOT/stale-remote.git" update-ref refs/heads/main \
    "$(git --git-dir="$TMP_ROOT/stale-remote.git" rev-parse concurrent-advance)"
if run_fastlane "$stale_repo" --base-sha "$stale_base" --confirm YES-DIRECT-MAIN >/dev/null 2>&1; then
    fail "stale registered base was accepted"
fi

risk_repo=$(create_fixture risk)
risk_base=$(git -C "$risk_repo" rev-parse origin/main)
printf '# policy\n' > "$risk_repo/AGENTS.md"
git -C "$risk_repo" add AGENTS.md
git -C "$risk_repo" commit --quiet -m policy
if run_fastlane "$risk_repo" --base-sha "$risk_base" --confirm YES-DIRECT-MAIN >/dev/null 2>&1; then
    fail "high-risk change was accepted without explicit review override"
fi
run_fastlane "$risk_repo" --base-sha "$risk_base" --confirm YES-DIRECT-MAIN \
    --allow-high-risk YES-HIGH-RISK-REVIEWED > "$TMP_ROOT/risk.log"

for topic in gates workflow; do
    topic_repo=$(create_fixture "$topic")
    topic_base=$(git -C "$topic_repo" rev-parse origin/main)
    mkdir -p "$topic_repo/docs/agent-rules"
    path="docs/agent-rules/$topic.md"
    printf '# policy\n' > "$topic_repo/$path"
    git -C "$topic_repo" add "$path"
    git -C "$topic_repo" commit --quiet -m policy
    if run_fastlane "$topic_repo" --base-sha "$topic_base" --confirm YES-DIRECT-MAIN --dry-run > "$TMP_ROOT/$topic.log" 2>&1; then
        fail "$path bypassed high-risk review"
    fi
    grep -Fq 'High-risk files require PR' "$TMP_ROOT/$topic.log" || fail "wrong rejection for $path"
done

dry_repo=$(create_fixture dry)
dry_base=$(git -C "$dry_repo" rev-parse origin/main)
dry_remote_before=$(git --git-dir="$TMP_ROOT/dry-remote.git" rev-parse main)
run_fastlane "$dry_repo" --base-sha "$dry_base" --confirm YES-DIRECT-MAIN --dry-run \
    > "$TMP_ROOT/dry.log"
[[ "$(git --git-dir="$TMP_ROOT/dry-remote.git" rev-parse main)" == "$dry_remote_before" ]] \
    || fail "dry-run changed remote main"
grep -Fq 'FASTLANE_DRY_RUN: git push origin HEAD:refs/heads/main' "$TMP_ROOT/dry.log" \
    || fail "dry-run receipt missing"

crlf_repo=$(create_fixture crlf)
crlf_base=$(git -C "$crlf_repo" rev-parse origin/main)
printf 'first\r\nsecond\r\n' > "$crlf_repo/web-admin/src/crlf.ts"
git -C "$crlf_repo" add web-admin/src/crlf.ts
git -C "$crlf_repo" commit --quiet -m "add CRLF source"
crlf_head=$(git -C "$crlf_repo" rev-parse HEAD)
run_fastlane "$crlf_repo" --base-sha "$crlf_base" --confirm YES-DIRECT-MAIN \
    > "$TMP_ROOT/crlf.log"
[[ "$(git --git-dir="$TMP_ROOT/crlf-remote.git" rev-parse main)" == "$crlf_head" ]] \
    || fail "valid CRLF commit did not fast-forward main"

if grep -Ev '^\s*#' "$FASTLANE" | grep -Eq 'git push.*(--force|--force-with-lease)'; then
    fail "fastlane script contains a force-push path"
fi

# PR mode uses a fake gh and a local bare remote. Only the MERGED response moves main.
FAKE_BIN="$TMP_ROOT/fake-bin"
mkdir -p "$FAKE_BIN"
cat > "$FAKE_BIN/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
echo "$*" >> "$FAKE_GH_DIR/calls.log"
head=$(git rev-parse HEAD)
case "$1 $2" in
    "pr list")
        if [[ "$SCENARIO" == reused ]]; then echo 77; fi
        ;;
    "pr create") echo "https://github.example/o/r/pull/77" ;;
    "pr view")
        [[ "$3 $4 $5 $6" == '77 --json id,headRefOid,state,statusCheckRollup --jq' ]] || exit 9
        checks='[{"status":"COMPLETED","conclusion":"SUCCESS"},{"status":"COMPLETED","conclusion":"SKIPPED"},{"state":"SUCCESS"}]'
        state=OPEN
        case "$SCENARIO" in
            empty) checks='[]' ;;
            pending-then-green)
                if [[ ! -f "$FAKE_GH_DIR/pending-reported" ]]; then
                    touch "$FAKE_GH_DIR/pending-reported"
                    checks='[{"status":"COMPLETED","conclusion":"SUCCESS"},{"state":"PENDING"}]'
                elif [[ ! -f "$FAKE_GH_DIR/enqueued" ]]; then
                    touch "$FAKE_GH_DIR/green-reported"
                fi
                ;;
            red) checks='[{"state":"FAILURE"}]' ;;
            head-before) head=1111111111111111111111111111111111111111 ;;
            red-after)
                if [[ -f "$FAKE_GH_DIR/enqueued" ]]; then
                    checks='[{"status":"COMPLETED","conclusion":"CANCELLED"}]'
                fi
                ;;
            flaky)
                if [[ ! -f "$FAKE_GH_DIR/check-error" ]]; then
                    touch "$FAKE_GH_DIR/check-error"
                    echo 'gh: temporary check read failure' >&2
                    exit 1
                fi
                ;;
        esac
        jq -nr --arg id PR_fixture --arg head "$head" --arg state "$state" --argjson checks "$checks" \
            '{id:$id,headRefOid:$head,state:$state,statusCheckRollup:$checks} | '"$7"
        ;;
    "api graphql")
        case "$*" in
            *enqueuePullRequest*)
                [[ "$*" == *'expectedHeadOid:$h'* && "$*" == *'id=PR_fixture'* && "$*" == *"h=$head" ]] || exit 9
                [[ ! -f "$FAKE_GH_DIR/enqueued" ]] || { echo 'duplicate enqueue' >&2; exit 9; }
                if [[ "$SCENARIO" == pending-then-green ]]; then
                    [[ -f "$FAKE_GH_DIR/green-reported" ]] || { echo 'enqueued with pending checks' >&2; exit 9; }
                fi
                if [[ "$SCENARIO" == flaky && ! -f "$FAKE_GH_DIR/enqueue-error" ]]; then
                    touch "$FAKE_GH_DIR/enqueue-error"
                    echo 'gh: temporary enqueue failure' >&2
                    exit 1
                fi
                touch "$FAKE_GH_DIR/enqueued"
                if [[ "$SCENARIO" == lost-response ]]; then
                    echo 'gh: lost enqueue response' >&2
                    exit 1
                fi
                echo '{"data":{"enqueuePullRequest":{"mergeQueueEntry":{"state":"QUEUED"}}}}'
                ;;
            *isInMergeQueue*)
                [[ "$3 $4 $5 $7" == '-f id=PR_fixture -f --jq' ]] || exit 9
                state=OPEN in_queue=false sha=''
                if [[ -f "$FAKE_GH_DIR/enqueued" ]]; then
                    if [[ "$SCENARIO" == flaky && ! -f "$FAKE_GH_DIR/queue-error" ]]; then
                        touch "$FAKE_GH_DIR/queue-error"
                        echo 'gh: temporary queue read failure' >&2
                        exit 1
                    fi
                    in_queue=true
                    if [[ "$SCENARIO" == head-after ]]; then
                        head=1111111111111111111111111111111111111111
                    fi
                    if [[ ! -f "$FAKE_GH_DIR/seen-queued" ]]; then
                        touch "$FAKE_GH_DIR/seen-queued"
                    else
                        case "$SCENARIO" in
                            dequeued) in_queue=false ;;
                            merged|flaky|lost-response|reused|pending-then-green|merged-off-main)
                                remote=$(git remote get-url origin)
                                sha=$(git commit-tree 'HEAD^{tree}' -p origin/main -m 'Squash merge fixture')
                                printf '%s\n' "$sha" > "$FAKE_GH_DIR/merge-oid"
                                if [[ "$SCENARIO" != merged-off-main ]]; then
                                    git push --quiet "$remote" "$sha:refs/heads/main"
                                fi
                                state=MERGED in_queue=false
                                ;;
                        esac
                    fi
                fi
                jq -nr --arg head "$head" --arg state "$state" --argjson queued "$in_queue" --arg sha "$sha" \
                    '{data:{node:{headRefOid:$head,state:$state,isInMergeQueue:$queued,mergeCommit:{oid:$sha}}}} | '"$8"
                ;;
            *) echo "fake gh: unexpected GraphQL call: $*" >&2; exit 9 ;;
        esac
        ;;
    *) echo "fake gh: unexpected call: $*" >&2; exit 9 ;;
esac
EOF
# Virtual clock gives the full polling sequence on both fast and slow hosts.
cat > "$FAKE_BIN/date" <<'EOF'
#!/usr/bin/env bash
cat "$FAKE_GH_DIR/clock"
EOF
cat > "$FAKE_BIN/sleep" <<'EOF'
#!/usr/bin/env bash
read -r now < "$FAKE_GH_DIR/clock"
printf '%s\n' "$((now + $1))" > "$FAKE_GH_DIR/clock"
EOF
chmod +x "$FAKE_BIN/"*

assert_pr_case() {
    local scenario="$1" expected_rc="$2" expected_enqueues="$3" diagnostic="$4"
    local repo base head dir log rc=0 expected_main
    repo=$(create_fixture "pr-$scenario")
    base=$(git -C "$repo" rev-parse origin/main)
    head=$(git -C "$repo" rev-parse HEAD)
    dir="$TMP_ROOT/gh-$scenario"
    mkdir -p "$dir"
    printf '0\n' > "$dir/clock"
    log="$dir/run.log"
    (cd "$repo" && PATH="$FAKE_BIN:$PATH" SCENARIO="$scenario" FAKE_GH_DIR="$dir" \
        FASTLANE_PUBLISH_MODE=pr FASTLANE_SETTLE_SECONDS=0 FASTLANE_POLL_SECONDS=1 FASTLANE_CHECK_TIMEOUT=5 \
        bash scripts/deploy/publish-main-fastlane.sh --base-sha "$base" --confirm YES-DIRECT-MAIN) \
        > "$log" 2>&1 || rc=$?
    if [[ "$rc" != "$expected_rc" ]] || ! grep -Fq "$diagnostic" "$log"; then
        cat "$log" >&2
        fail "$scenario: expected rc=$expected_rc and '$diagnostic', got rc=$rc"
    fi
    expected_main="$base"
    if [[ "$expected_rc" == 0 ]]; then
        [[ -f "$dir/seen-queued" ]] || fail "$scenario: queue was never observed"
        read -r expected_main < "$dir/merge-oid"
        [[ "$expected_main" != "$head" ]] || fail "$scenario: fixture did not create a separate merge commit"
        grep -Fxq "FASTLANE_PUBLISHED main=$expected_main pr=77" "$log" || fail "$scenario: missing publish receipt"
    elif grep -q '^FASTLANE_PUBLISHED' "$log"; then
        fail "$scenario: emitted a publish receipt on failure"
    fi
    [[ "$(git --git-dir="$repo-remote.git" rev-parse main)" == "$expected_main" ]] || fail "$scenario: wrong main OID"
    [[ "$(git --git-dir="$repo-remote.git" rev-parse codex/fixture)" == "$head" ]] || fail "$scenario: branch was not pushed"
    [[ "$(grep -c 'enqueuePullRequest' "$dir/calls.log" || true)" == "$expected_enqueues" ]] || fail "$scenario: wrong enqueue call count"
    if grep -q '^pr merge ' "$dir/calls.log"; then fail "$scenario: called gh pr merge"; fi
    if [[ "$scenario" == reused ]] && grep -q '^pr create ' "$dir/calls.log"; then fail "$scenario: opened an extra PR"; fi
    printf 'ok - %s (rc=%s, enqueue calls=%s)\n' "$scenario" "$rc" "$expected_enqueues"
}

assert_pr_case merged 0 1 FASTLANE_PUBLISHED
assert_pr_case dequeued 1 1 'left the merge queue while OPEN'
assert_pr_case empty 1 0 '(pending=0 total=0)'
assert_pr_case head-before 1 0 'head moved to'
assert_pr_case head-after 1 1 'during merge queue processing'
assert_pr_case timeout 1 1 'not merged within 5s (enqueue confirmed=1)'
assert_pr_case red 1 0 '1 failing/cancelled check(s)'
assert_pr_case red-after 1 1 '1 failing/cancelled check(s)'
assert_pr_case flaky 0 2 'temporary queue read failure'
grep -q 'temporary check read failure' "$TMP_ROOT/gh-flaky/run.log"
grep -q 'temporary enqueue failure' "$TMP_ROOT/gh-flaky/run.log"
assert_pr_case lost-response 0 1 'lost enqueue response'
assert_pr_case reused 0 1 FASTLANE_PUBLISHED
assert_pr_case pending-then-green 0 1 FASTLANE_PUBLISHED
assert_pr_case merged-off-main 1 1 'is not on origin/main'

echo "PASS: fastlane guards confirmation, cleanliness, ACTIVE, stale base, risk, CRLF, no-force push; 13 PR queue cases"
