#!/usr/bin/env python3
"""判断这次 PR 有没有改到某道闸的触发路径, 往 $GITHUB_OUTPUT 写 run=true|false。

为什么有它 (2026-11-12, 合并队列第 1 步):
  要把检查设成「必需」并开合并队列, 每个检查必须在 pull_request 上【总是】报告结果。
  workflow 级 `on.pull_request.paths` 过滤掉的 run 根本不会出现 ⇒ 必需检查永远挂起。
  ⇒ pull_request 不再带 paths, 改由每个 workflow 的 `changes` 作业调用本脚本判定;
  原作业 `needs: changes` 并按 run 决定跑不跑 (被 if 跳过的作业对必需检查算通过)。

触发路径清单: scripts/ci/trigger-paths/<workflow 名>.txt, 一行一个 glob, `#` 起注释。
glob 语义对齐 GitHub Actions 的 paths 过滤:
  `**`  跨目录匹配任意字符 (`a/**` 匹配 a 下全部文件; `**/x` 匹配任意深度的 x, 含根)
  `*`   不跨 `/`
  `?`   单个非 `/` 字符
  `!p`  取反: 按顺序求值, 最后一条命中的模式决定结果 (与 GitHub 相同)

判定 (⛔ 不许因为没量到而跳过 —— 宁可多跑):
  事件不是 pull_request / merge_group ⇒ run=true (push/schedule/dispatch 行为不变)
  merge_group (2026-11-19 Steve「合并组只跑改动相关检查」): base=merge_group.base_sha, head=merge_group.head_sha。
    ⚠️ base 是合并组提交的父提交: 队首是 main, 排第 2 位起是【前一组】的提交 (实测 pr-1957 组的父 =
    pr-1956 组的 head)。所以 diff 只是本组自己 (本 PR) 的改动, 不含排在前面的 PR。
    🔴 安全前提: ruleset 25791147 的合并队列 grouping_strategy=ALLGREEN —— 每一组都必须自己全绿。
    第 k 组跳过某道闸 ⇔ 本 PR 没碰它的路径 ⇒ 这道闸在第 k 组的结果等于第 k-1 组的结果, 而第 k-1 组已被要求过绿。
    改成 HEADGREEN (只要求队头组绿) 时这个前提不成立: 前面改 Java 的 PR 会跟着后面只改文档的组一起合入,
    Java Gate 实际没跑完 —— 改 grouping_strategy 前必须先把本脚本改回 merge_group 全量。
    已接受的风险: 触发清单漏一条路径时, 队列不再全量兜底, 要到下一个碰到它的 PR 才发现。
    此前 merge_group 一律全量: 一组 22 个作业 vs PR 一次 10 个, 队列每重排一次就再跑一整套。
  workflow_dispatch 且步骤 env 给了 DISPATCH_BASE_SHA (2026-12-15, 手动派发的集成车):
    按 DISPATCH_BASE_SHA...HEAD 的 diff 判, 与 pull_request 同一套规则。三点 diff 取的是共同祖先之后本车自己的改动,
    所以传旧一点的 main 也只多不少。没给 DISPATCH_BASE_SHA ⇒ 仍 run=true (红线车不传即全量)。
    背景: 12-14 合入的 42 辆车里 16 辆没改 Java, Java Gate 每辆仍全量 10 个分片 (约 134 job 分钟)。
    只有 workflow 的 filter 步骤显式接了 DISPATCH_BASE_SHA 才生效; 没接的 workflow 行为不变。
  base/head sha 缺失、git 出错、diff 为空 ⇒ run=true 并打 ::warning::
  有任一变更文件命中                ⇒ run=true
  全部不命中                        ⇒ run=false

退出码: 0 = 做出了判定 (含兜底的 true); 2 = 用法错误 / 清单读不到或为空 (仪器坏了, 让作业红,
下游 `needs.changes.outputs.run != 'false'` 因输出为空仍然会跑)。
"""
import argparse
import os
import re
import subprocess
import sys


def glob_to_regex(pattern):
    """GitHub Actions paths glob → 编译好的正则 (整串匹配)。"""
    i, n, out = 0, len(pattern), []
    while i < n:
        c = pattern[i]
        if c == "*":
            if i + 1 < n and pattern[i + 1] == "*":
                # `**`
                j = i + 2
                if j < n and pattern[j] == "/":
                    # `**/` : 零个或多个目录
                    out.append("(?:.*/)?")
                    i = j + 1
                else:
                    out.append(".*")
                    i = j
                continue
            out.append("[^/]*")
        elif c == "?":
            out.append("[^/]")
        else:
            out.append(re.escape(c))
        i += 1
    return re.compile("^" + "".join(out) + "$")


def read_patterns(path):
    """读清单: 去掉整行注释与行尾 ` # 注释`, 保留顺序。"""
    pats = []
    with open(path, encoding="utf-8") as fh:
        for raw in fh:
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            line = re.sub(r"\s+#.*$", "", line).strip()
            if line:
                pats.append(line)
    return pats


def matches(path, compiled):
    """按顺序求值, 最后一条命中的模式说了算 (取反模式命中 ⇒ 排除)。"""
    hit = False
    for negate, rx in compiled:
        if rx.match(path):
            hit = not negate
    return hit


def compile_patterns(pats):
    out = []
    for p in pats:
        negate = p.startswith("!")
        out.append((negate, glob_to_regex(p[1:] if negate else p)))
    return out


def changed_files(base, head, cwd=None):
    """git diff --name-only base...head; 失败返回 (None, 原因)。"""
    for sha in (base, head):
        r = subprocess.run(["git", "cat-file", "-e", sha + "^{commit}"], cwd=cwd,
                           capture_output=True, text=True)
        if r.returncode != 0:
            return None, "本地没有提交 %s (rc=%d)" % (sha, r.returncode)
    # --no-renames: 改名时旧路径与新路径都列出 (宁可多命中)。
    r = subprocess.run(["git", "diff", "--name-only", "--no-renames", "%s...%s" % (base, head)],
                       cwd=cwd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if r.returncode != 0:
        return None, "git diff rc=%d: %s" % (r.returncode, r.stderr.strip()[:300])
    return [l.strip() for l in r.stdout.splitlines() if l.strip()], None


def dispatch_base_is_first_parent(base, head, cwd=None):
    """派发基线必须解析成 head 的第一父; 任何取不到/对不上都返回 (False, 原因)。"""
    rb = subprocess.run(["git", "rev-parse", "--verify", "-q", base + "^{commit}"], cwd=cwd,
                        capture_output=True, text=True)
    rp = subprocess.run(["git", "rev-parse", "--verify", "-q", head + "^1"], cwd=cwd,
                        capture_output=True, text=True)
    if rb.returncode != 0 or not rb.stdout.strip():
        return False, "解析不了基线 %s" % base
    if rp.returncode != 0 or not rp.stdout.strip():
        return False, "取不到 %s 的第一父 (浅克隆或无父提交)" % head
    if rb.stdout.strip() != rp.stdout.strip():
        return False, "基线 %s ≠ 第一父 %s" % (rb.stdout.strip()[:10], rp.stdout.strip()[:10])
    return True, None


# 按 diff 判定的事件; 其余事件一律 run=true。
DIFF_EVENTS = ("pull_request", "merge_group")


def decide(event, base, head, pats, cwd=None, dispatch_base=""):
    """返回 (run, changed_n, matched_list, warning)。"""
    if event == "workflow_dispatch" and dispatch_base:
        # 手动派发: 派发方给了对比基线才按 diff 判; head 取签出的提交。
        base, head = dispatch_base, head or "HEAD"
        # 基线必须恰好是这辆车的第一父 (车 = main 尖 + 各头的合并提交)。传成车分支上的某个提交
        # (如 HEAD~1) 时三点 diff 会漏掉车里更早的改动而误跳分片 —— 对不上就按 run=true 处理。
        ok, why = dispatch_base_is_first_parent(base, head, cwd)
        if not ok:
            return True, None, [], "派发基线不是车的第一父 (%s), 按 run=true 处理" % why
    elif event not in DIFF_EVENTS:
        return True, None, [], None
    if not base or not head:
        return True, None, [], "base/head sha 缺失 (base=%r head=%r), 按 run=true 处理" % (base, head)
    files, err = changed_files(base, head, cwd)
    if files is None:
        return True, None, [], "取不到 diff (%s), 按 run=true 处理" % err
    if not files:
        return True, 0, [], "diff 为空 (0 个变更文件), 读数可疑, 按 run=true 处理"
    compiled = compile_patterns(pats)
    hit = [f for f in files if matches(f, compiled)]
    return bool(hit), len(files), hit, None


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--patterns", required=True, help="触发路径清单文件")
    ap.add_argument("--event", default=os.environ.get("EVENT_NAME") or os.environ.get("GITHUB_EVENT_NAME", ""))
    ap.add_argument("--base", default=os.environ.get("BASE_SHA", ""))
    ap.add_argument("--head", default=os.environ.get("HEAD_SHA", ""))
    ap.add_argument("--dispatch-base", default=os.environ.get("DISPATCH_BASE_SHA", "").strip(),
                    help="workflow_dispatch 的对比基线 (默认 $DISPATCH_BASE_SHA; 为空则派发一律 run=true)")
    ap.add_argument("--output", default=os.environ.get("GITHUB_OUTPUT", ""),
                    help="写 run=... 的文件 (默认 $GITHUB_OUTPUT; 为空则只打印)")
    a = ap.parse_args(argv)

    try:
        pats = read_patterns(a.patterns)
    except OSError as e:
        print("::error::读不到触发路径清单 %s: %s" % (a.patterns, e))
        return 2
    if not [p for p in pats if not p.startswith("!")]:
        print("::error::触发路径清单 %s 没有任何正向模式 —— 仪器坏了, ⛔ 不当成「不用跑」" % a.patterns)
        return 2

    run, n, hit, warn = decide(a.event, a.base, a.head, pats, dispatch_base=a.dispatch_base)
    if warn:
        print("::warning::changed-paths: " + warn)
    value = "true" if run else "false"
    by_dispatch = a.event == "workflow_dispatch" and bool(a.dispatch_base)
    print("READING: event=%s base=%s head=%s changed_files=%s matched=%d run=%s patterns=%s(%d)"
          % (a.event or "<empty>", (a.dispatch_base if by_dispatch else a.base) or "<empty>",
             ("HEAD" if by_dispatch and not a.head else a.head) or "<empty>",
             "n/a" if n is None else n, len(hit), value, a.patterns, len(pats)))
    for f in hit[:20]:
        print("  matched: " + f)
    if len(hit) > 20:
        print("  ... 另有 %d 个命中" % (len(hit) - 20))
    if a.output:
        with open(a.output, "a", encoding="utf-8", newline="") as fh:
            fh.write("run=%s\n" % value)
    return 0


if __name__ == "__main__":
    sys.exit(main())
