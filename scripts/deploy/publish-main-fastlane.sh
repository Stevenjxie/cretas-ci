#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
REMOTE="origin"
BASE_SHA=""
CONFIRM=""
HIGH_RISK_CONFIRM=""
TASK_ID=""
DRY_RUN=0

usage() {
    cat <<'EOF'
Usage: publish-main-fastlane.sh --base-sha <sha> --confirm YES-DIRECT-MAIN
       [--remote origin] [--task-id <ID>]
       [--allow-high-risk YES-HIGH-RISK-REVIEWED] [--dry-run]

Publish a reviewed codex/* branch to main. Since 2026-11-13 main requires status
checks, so the default mode pushes the branch, opens (or reuses) a PR, waits for
every check to finish with no failure, then enqueues the checked head and waits
for GitHub to report MERGED.
FASTLANE_PUBLISH_MODE=direct keeps the old fast-forward push (local fixtures /
offline main only). The command never force-pushes. Production deployment
remains a separate step.
Docs-only batches (docs/, .claude/, *.md; not touching docs/dispatch/) skip
the ACTIVE ledger gate; high-risk path gating always applies.

--task-id scopes the ACTIVE gate to one batch: the named task must no longer
be unfinished, while unrelated in-flight tasks owned by other sessions are
ignored. Without it the gate requires an entirely empty in-flight section,
which in practice never holds.
EOF
}

fail() {
    echo "FASTLANE REJECTED: $*" >&2
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --base-sha)
            [[ $# -ge 2 ]] || fail "--base-sha requires a value"
            BASE_SHA="$2"
            shift 2
            ;;
        --remote)
            [[ $# -ge 2 ]] || fail "--remote requires a value"
            REMOTE="$2"
            shift 2
            ;;
        --confirm)
            [[ $# -ge 2 ]] || fail "--confirm requires a value"
            CONFIRM="$2"
            shift 2
            ;;
        --allow-high-risk)
            [[ $# -ge 2 ]] || fail "--allow-high-risk requires a value"
            HIGH_RISK_CONFIRM="$2"
            shift 2
            ;;
        --task-id)
            [[ $# -ge 2 ]] || fail "--task-id requires a value"
            TASK_ID="$2"
            shift 2
            ;;
        --dry-run)
            DRY_RUN=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            usage >&2
            fail "unknown argument: $1"
            ;;
    esac
done

[[ -n "$BASE_SHA" ]] || fail "--base-sha is required"
[[ "$CONFIRM" == "YES-DIRECT-MAIN" ]] \
    || fail "explicit --confirm YES-DIRECT-MAIN is required"
[[ "$REMOTE" =~ ^[A-Za-z0-9._-]+$ ]] || fail "remote must be a configured Git remote name"

cd "$ROOT_DIR"

branch=$(git symbolic-ref --quiet --short HEAD 2>/dev/null) \
    || fail "detached HEAD is not eligible"
[[ "$branch" == codex/* ]] || fail "branch must use the codex/* prefix (got $branch)"

[[ -z "$(git status --porcelain)" ]] || fail "worktree must be clean"
git cat-file -e "${BASE_SHA}^{commit}" 2>/dev/null || fail "base commit does not resolve: $BASE_SHA"

git fetch "$REMOTE" main --quiet
remote_main=$(git rev-parse "$REMOTE/main")
[[ "$remote_main" == "$BASE_SHA" ]] \
    || fail "origin/main advanced: expected $BASE_SHA, found $remote_main"

head_sha=$(git rev-parse HEAD)
git merge-base --is-ancestor "$BASE_SHA" "$head_sha" \
    || fail "HEAD is not a descendant of the registered base"

if [[ -n "$(git rev-list --merges "$BASE_SHA..$head_sha")" ]]; then
    fail "fastlane history must be linear; merge commits require the PR path"
fi

changed_files=$(git diff --name-only "$BASE_SHA..$head_sha")
[[ -n "$changed_files" ]] || fail "no committed changes to publish"
git -c core.whitespace=cr-at-eol diff --check "$BASE_SHA..$head_sha"

# The ledger has a hard shape (each in-flight row <= 300 chars, no ### journal
# sections, no merged rows). Push-time is the only moment a fastlane batch is
# seen before it lands on main, so run the same check CI runs. Skipped when the
# checker is absent (test harness repos copy only this script).
if grep -qx 'docs/dispatch/ACTIVE.md' <<<"$changed_files" && [[ -f scripts/ci/check_dispatch_active.py ]]; then
    ledger_py=""
    for c in python3 python; do
        if command -v "$c" >/dev/null 2>&1; then ledger_py="$c"; break; fi
    done
    [[ -n "$ledger_py" ]] || fail "docs/dispatch/ACTIVE.md changed but no python is available to run scripts/ci/check_dispatch_active.py"
    "$ledger_py" scripts/ci/check_dispatch_active.py --repo . \
        || fail "docs/dispatch/ACTIVE.md violates the ledger cap (<= 300 chars per row, no ### sections, no merged rows, <= 30,000 bytes); move detail to docs/dispatch/archive/"
fi

# Docs-only batches are not ledger-registered work; the ACTIVE gate exists so a
# coordinator archives its OWN batch in the same commit. Skip it when every
# changed file is docs-class AND none touches the ledger itself. High-risk path
# gating below still applies unconditionally.
docs_only=1
while IFS= read -r path; do
    case "$path" in
        docs/dispatch/*) docs_only=0; break ;;
        docs/*|.claude/*|*.md|.gitignore) ;;
        *) docs_only=0; break ;;
    esac
done <<<"$changed_files"

if [[ -f docs/dispatch/ACTIVE.md && "$docs_only" -ne 1 ]]; then
    in_flight=$(awk '
        /^## Scope / { exit }
        { print }
    ' docs/dispatch/ACTIVE.md)
    if [[ -n "$TASK_ID" ]]; then
        # Scoping only means anything if the ID is real. An ID the ledger has
        # never recorded is a typo, and treating "no matching unfinished row" as
        # a pass would silently downgrade the gate to a no-op for that publish.
        # -w, not a bare substring match: a truncated typo like MY-TASK-4 would
        # otherwise "match" the real MY-TASK-42 and sail straight through.
        if ! grep -rwqF -- "$TASK_ID" docs/dispatch/ 2>/dev/null; then
            fail "task $TASK_ID appears nowhere under docs/dispatch/ (ACTIVE or archives); check the ID for a typo"
        fi
        # Scoped gate. The ledger normally carries dozens of unrelated in-flight
        # tasks owned by other sessions, which makes the unscoped form reject
        # every non-docs publish regardless of the caller's own state. The gate
        # exists so a coordinator archives ITS OWN batch in the same commit, so
        # check exactly that: the caller's row must no longer be unfinished.
        if grep -F -- "$TASK_ID" <<<"$in_flight" \
            | grep -Eq '`(queued|claimed|in-progress|review|blocked)`'; then
            fail "task $TASK_ID is still unfinished in ACTIVE; archive it in the same commit"
        fi
    elif grep -Eq '`(queued|claimed|in-progress|review|blocked)`' <<<"$in_flight"; then
        fail "ACTIVE still contains unfinished tasks; archive and release scope locks in the same commit (pass --task-id <ID> to scope this gate to your own batch)"
    fi
fi

high_risk_files=""
while IFS= read -r path; do
    case "$path" in
        AGENTS.md|docs/agent-rules/gates.md|docs/agent-rules/workflow.md|\
        .codex/rules/*|.agents/skills/*|.github/workflows/*|scripts/deploy/*|\
        backend/java/cretas-api/src/main/resources/db/*|\
        backend/java/cretas-api/src/main/java/com/cretas/aims/entity/*|\
        backend/java/cretas-api/src/main/java/com/cretas/aims/repository/*|\
        backend/java/cretas-api/src/main/java/com/cretas/aims/security/*)
            high_risk_files+="${path}"$'\n'
            ;;
    esac
done <<<"$changed_files"

if [[ -n "$high_risk_files" && "$HIGH_RISK_CONFIRM" != "YES-HIGH-RISK-REVIEWED" ]]; then
    printf 'High-risk files require PR or explicit owner override:\n%s' "$high_risk_files" >&2
    fail "use --allow-high-risk YES-HIGH-RISK-REVIEWED only after the required deep gates pass"
fi

preflight="$ROOT_DIR/scripts/deploy/release-preflight.sh"
[[ -x "$preflight" || -f "$preflight" ]] || fail "release preflight is missing"
bash "$preflight" --allow-non-main --skip-fetch

# 发布方式 (2026-11-13 Steve 拍板: fastlane 改走 PR):
#   pr     (默认) main 设了必需检查与合并队列, GitHub 拒收直推 main。
#          推分支 -> 开/复用 PR -> 等全部检查结束且无红 -> 按头 SHA 入队 -> 等 MERGED。
#          文档类 PR 上大部分闸会被 changes 作业判为跳过, 通常几分钟就结束。
#   direct 旧行为 (直推 main), 只给本地夹具测试和 GitHub 不可用时的离线 main 用; 对 GitHub 上的 main 会被规则拒收。
MODE="${FASTLANE_PUBLISH_MODE:-pr}"
[[ "$MODE" == pr || "$MODE" == direct ]] || fail "FASTLANE_PUBLISH_MODE must be pr or direct (got $MODE)"

echo "FASTLANE_READY branch=$branch base=$BASE_SHA head=$head_sha mode=$MODE"
if [[ "$DRY_RUN" == "1" ]]; then
    if [[ "$MODE" == direct ]]; then
        echo "FASTLANE_DRY_RUN: git push $REMOTE HEAD:refs/heads/main"
    else
        echo "FASTLANE_DRY_RUN: git push $REMOTE HEAD:refs/heads/$branch; PR -> wait checks -> enqueue -> wait MERGED"
    fi
    exit 0
fi

if [[ "$MODE" == direct ]]; then
    # Deliberately omit --force/--force-with-lease. A concurrent main advance must
    # make this push fail instead of rewriting shared history.
    git push "$REMOTE" HEAD:refs/heads/main
    git fetch "$REMOTE" main --quiet
    published_main=$(git rev-parse "$REMOTE/main")
    [[ "$published_main" == "$head_sha" ]] \
        || fail "post-push origin/main mismatch: expected $head_sha, found $published_main"

    bash "$preflight" --skip-fetch
    echo "FASTLANE_PUBLISHED main=$published_main"
    exit 0
fi

command -v gh >/dev/null 2>&1 || fail "gh CLI is required: main requires status checks, so publishing goes through a PR"
source "$ROOT_DIR/.claude/tools/merge-queue.sh"
POLL="${FASTLANE_POLL_SECONDS:-20}"
SETTLE="${FASTLANE_SETTLE_SECONDS:-45}"
CHECK_TIMEOUT="${FASTLANE_CHECK_TIMEOUT:-2400}"

# 同样不带 --force: 远端同名分支历史分叉时让它失败, 不改写别人的东西。
git push --quiet "$REMOTE" "HEAD:refs/heads/$branch" \
    || fail "push of $branch failed (remote branch diverged?)"

pr=$(gh pr list --head "$branch" --base main --state open --json number --jq '.[0].number // empty')
if [[ -z "$pr" ]]; then
    title=$(git log -1 --format=%s "$head_sha")
    body="fastlane 发布 (scripts/deploy/publish-main-fastlane.sh): base=$BASE_SHA head=$head_sha。等全部检查结束且无红后由脚本提交合并队列。"
    pr_url=$(gh pr create --base main --head "$branch" --title "$title" --body "$body") \
        || fail "gh pr create failed"
    pr="${pr_url##*/}"
fi
[[ "$pr" =~ ^[0-9]+$ ]] || fail "could not create or find the PR for $branch (got '$pr')"
echo "FASTLANE_PR=$pr"

read_pr_checks() {
    local status_line
    if ! status_line=$(gh pr view "$pr" --json id,headRefOid,state,statusCheckRollup \
        --jq '
        def passed: . == "SUCCESS" or . == "NEUTRAL" or . == "SKIPPED";
        def pending: if has("status") then .status != "COMPLETED"
                     else .state == "PENDING" or .state == "EXPECTED" end;
        .statusCheckRollup as $checks |
        "\(.id) \(.headRefOid) \(.state) \([$checks[] | select(pending)] | length) \([$checks[] | select((pending | not) and ((.conclusion // .state) | passed | not))] | length) \($checks | length)"
        ' 2>&1); then
        echo "FASTLANE_RETRY pr=$pr could not read PR checks: $status_line" >&2
        return 1
    fi
    read -r pr_id pr_head pr_state pending bad total <<<"$status_line"
    [[ -n "$pr_id" && "$pr_head" =~ ^[0-9a-f]{40}$ && "$pending" =~ ^[0-9]+$ && "$bad" =~ ^[0-9]+$ && "$total" =~ ^[0-9]+$ ]]
}

check_head_and_failures() {
    [[ "$pr_head" == "$head_sha" ]] || fail "PR #$pr head moved to $pr_head (expected $head_sha)"
    [[ "$bad" == 0 ]] || fail "PR #$pr has $bad failing/cancelled check(s)"
}

# 刚推完时检查还没全部登记, 先等一会儿再判「全部结束」。
sleep "$SETTLE"
deadline=$(( $(date +%s) + CHECK_TIMEOUT ))
pending=unknown total=unknown
while [[ $(date +%s) -lt $deadline ]]; do
    if ! read_pr_checks; then
        sleep "$POLL"
        continue
    fi
    check_head_and_failures
    [[ "$pr_state" == OPEN ]] || fail "PR #$pr ended as $pr_state before enqueue"
    if [[ "$total" -gt 0 && "$pending" == 0 ]]; then
        break
    fi
    sleep "$POLL"
done
[[ $(date +%s) -lt $deadline ]] || fail "PR #$pr checks did not finish within ${CHECK_TIMEOUT}s (pending=$pending total=$total)"
echo "FASTLANE_CHECKS_GREEN pr=$pr total=$total"

# A failed mutation may have reached GitHub. Reconcile the queue before retrying.
deadline=$(( $(date +%s) + CHECK_TIMEOUT ))
enqueued=0
missing=0
merge_sha=""
while :; do
    [[ $(date +%s) -lt $deadline ]] || fail "PR #$pr not merged within ${CHECK_TIMEOUT}s (enqueue confirmed=$enqueued)"
    if ! read_pr_checks; then
        sleep "$POLL"
        continue
    fi
    check_head_and_failures
    if ! queue_line=$(gh api graphql -f id="$pr_id" \
        -f query='query($id:ID!){node(id:$id){... on PullRequest{headRefOid state isInMergeQueue mergeCommit{oid}}}}' \
        --jq '.data.node | [.headRefOid, .state, (.isInMergeQueue | tostring), (.mergeCommit.oid // "")] | join(" ")' 2>&1); then
        echo "FASTLANE_RETRY pr=$pr could not read merge queue: $queue_line" >&2
        sleep "$POLL"
        continue
    fi
    read -r queue_head state in_queue merge_sha <<<"$queue_line"
    [[ "$queue_head" == "$head_sha" ]] || fail "PR #$pr head moved to $queue_head (expected $head_sha) during merge queue processing"
    case "$state" in
        MERGED)
            [[ "$merge_sha" =~ ^[0-9a-f]{40}$ ]] || fail "PR #$pr is MERGED without a merge commit OID"
            break
            ;;
        CLOSED) fail "PR #$pr ended as CLOSED" ;;
        OPEN) ;;
        *) fail "PR #$pr returned an unexpected merge queue state: $queue_line" ;;
    esac
    case "$in_queue" in
        true) enqueued=1; missing=0 ;;
        false)
            if [[ "$enqueued" == 1 ]]; then
                missing=$((missing + 1))
                [[ "$missing" -lt 2 ]] || fail "PR #$pr left the merge queue while OPEN"
            elif [[ "$total" -gt 0 && "$pending" == 0 ]]; then
                if enqueue_output=$(enqueue_pull_request gh "$pr_id" "$head_sha" 2>&1); then
                    enqueued=1
                    echo "FASTLANE_ENQUEUED pr=$pr head=$head_sha"
                else
                    echo "FASTLANE_RETRY pr=$pr enqueue failed: $enqueue_output" >&2
                fi
            fi
            ;;
        *) fail "PR #$pr returned an unexpected merge queue membership: $queue_line" ;;
    esac
    sleep "$POLL"
done
git fetch "$REMOTE" main --quiet
git merge-base --is-ancestor "$merge_sha" "$REMOTE/main" \
    || fail "merge commit $merge_sha of PR #$pr is not on $REMOTE/main"
echo "FASTLANE_PUBLISHED main=$merge_sha pr=$pr"
