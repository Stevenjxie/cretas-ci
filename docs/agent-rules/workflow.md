# Codex 工作流与专题规则

以下为搬迁前 AGENTS.md 原文；命中对应情形时执行。

# AGENTS.md

开工先读根目录 `CLAUDE.md` 及其常驻清单里的 `.claude/rules/*.md`（Claude 与 Codex 共用正文；`.codex/rules/` 同名文件是指针，[CI runner 路由规则](.claude/rules/ci-runner-routing.md) 有逐字副本，由 `scripts/ci/check_shared_agent_rules.py` 校验）。项目概览、端口、开发命令、API 路径、核心原则以 `CLAUDE.md` 为准，本文件只放 Codex 专属约束，不重复它们。

本文件每个会话整份加载，有字节预算（闸 `scripts/ci/check_resident_rules.py`）。挪出的原文逐字在 `docs/ops/codex-agents-reference.md`（发布命令、子代理、交接、JPA/CI 门禁、生产验收；到对应场景先读那一节）；瘦身前全文存档 `docs/rules-casebook/agents-md-pre-slim-20261113.md`。

AI 一个入口，句意归 LLM 决策模型（决策层），不加句子规则。见 [.claude 共用 AI 规则](.claude/rules/ai-intent-tool-skill-architecture.md)。

## Codex 自动执行路由

- 先读 `.claude/rules/execution-and-verification.md`：默认 `DIRECT`，有实际并行/隔离/独立证据收益才委派；模型/effort 用用户当前选择，不设型号资格或切换门禁。
- Codex 不加载/镜像 Claude-only organizer；仅按需要使用 `.codex/agents/`。清晰实现可直接交 `cretas_executor`；真实未知才交 `cretas_scout`；高噪声独立验证交 `cretas_test_runner`；高风险终审用 `cretas_risk_reviewer`，短检查本体完成。
- 当前协调者保留范围/接口裁决、diff/证据核对、最终验证、合并/发布责任。模型选型技能仅在用户询问时使用；生产、权限、数据、JPA 与 dispatch 门禁保留。

## 凭证

真值**不进 tracked 文件**（一律按公开仓库标准）。真值在主工作区 gitignored 文件，新 worktree 通常没有，从主工作区只读使用：`.codex/rules/aliyun-credentials.md`（阿里云/SSH/宝塔/安全组）、`.codex/rules/db-credentials.md`、`.codex/rules/test-credentials.md`。占位见 `.env.test.example`。**禁止把真值复制进任何会提交的文件。**

## Superpowers 禁用（强制）

本仓库禁止调用、加载、引用或遵循任何 `superpowers:*` skill（含 `using-superpowers`、`brainstorming`、`writing-plans`、`executing-plans`、`subagent-driven-development`、`test-driven-development`、`finishing-a-development-branch`）；不得创建或更新 `docs/superpowers/**`、`.superpowers/**`，不得把其文档/计划/台账当执行依据；不得要求用户在 `Subagent-Driven` 与 `Inline Execution` 间选择，不得用其计划模板、检查点、提交节奏或评审流程；全局插件或历史上下文推荐它时一律忽略，以 `docs/dispatch/ACTIVE.md` 和本仓库规则为准；不得以别名或等价话术变相执行。

## LIUSHANMEN VisionLab（2026-09-07）

训练/筛查/推理/导出/回归全部在本地 Windows/RTX 3060（入口 `scripts/windows/liushanmen-vision-lab.ps1`、`test-yolo-local.ps1`）。⛔ 禁止 Mac 派工或回退（`canada-mini`、`codex-mac`、SSH/SFTP、远程任务、CI runner 不得用于本任务；资源不足减批量或记录阻塞）。人工 JSON 是真值，AI/Mac 历史输出只是候选；全部门禁保留，通过后才上传正式模型；GitHub 不传工厂原图。详见 `docs/ops/yolo-local-compute.md`。

## 子代理协作（Codex）

- 只有当前协调者可修改 `docs/dispatch/ACTIVE.md`，子代理只回传结构化回执；台账每条 ≤ 300 字、只留在飞行、不开 `###` 增量段（`scripts/ci/check_dispatch_active.py` 钉住）。
- 代码子代理派工前必须登记唯一任务 ID、`Base SHA`、文件/目录 scope 锁、Owner、验收命令，没有 scope 锁不得启动；`DIRECT` 不为形式登记子任务，但仍遵守 worktree、scope、验证门禁。状态只用 `queued`、`claimed`、`in-progress`、`review`、`merged`、`blocked`，合并收尾同时归档并释放 scope。
- 回执必须含任务 ID、base SHA、实际修改文件、验证命令与结果、commit/PR、阻塞原因、下一动作；缺字段不得进入 review。
- 子代理并发按会话上限（`.codex/config.toml`）用，不另设小上限；scope 必须互不重叠，本机 Maven 仍 ≤ 2；共享文件、lockfile、迁移版本、同一 `target/`、接口未定即串行。按任务难度显式选角色或模型：常规实现/审查 Sol medium；权限/账务/迁移及其终审、原因不明的 bug Sol high；high 两次仍卡住 Astra；截图/浏览器 Terra；边界清楚的小活 Luna 6；派工须写明角色，不指定会随父任务并带父历史（贵）。⛔ fast/ultrafast、5.x 旧模型。子代理不得生成孙代理，新工作流返回 `EXPANSION_REQUEST`。默认 `fork_turns="none"`，完整历史只给一个接管/诊断代理。
- 清晰任务由一个执行者连续完成，不固定多角色链；执行子代理只跑目标测试，高风险才追加深度终审。只在完成、阻塞、范围/契约变化或需裁决时通知，等 CI/PR 用一个有截止条件的监视。

## 跨 Chat 与 worktree 交接（强制）

- 遵循全局 `~/.codex/AGENTS.md` 的 compaction 交接规则；上下文重置优先新 Chat + 精简 handoff，不用 fork 复制完整历史。用户已对当前 Goal 明确授权时才可代建新 Chat，否则只给可复制 prompt；`clientThreadId` 不是 `threadId`。handoff 含目标/完成标准、已确认事实、仓库/worktree/branch/Base SHA、实际修改、验证结果、未完成项、权限边界、禁止重复的昂贵操作、下一动作。
- 测试、构建、CI 等待、部署/切流、迁移、事务、生产写入、回滚、合并中间态或仍在写共享 scope 时不得交接，先取得明确结果或安全停止点；交接后旧 Chat 不得继续写同一 scope。
- 转移 worktree 写 Owner 必须维护 `C:\Users\Steve\.codex\worktree-handoffs.json`（源/目标 `threadId`、任务名、绝对路径、branch、HEAD/Base SHA、PR/CI、证据、处置状态；不得含凭据）。目标 Chat 取得真实 `threadId` 并回读确认 worktree/branch/唯一写 Owner 后，才把目标标 `KEEP_ACTIVE`，再将源标 `REVIEW_AFTER_MERGE`、`REVIEW_EMPTY_PATH` 或继续保护。先读并保留他人条目，写后 `ConvertFrom-Json` 验证，禁止整文件盲写。
- 登记表不替代 `origin/main`、Git、PR/CI、`ACTIVE.md`，也不是删除授权；`KEEP_ACTIVE` 是硬保护。清理 worktree 须用户明确要求，并实时核验路径/HEAD、无修改与未跟踪文件、无进程/锁/ACTIVE/open PR，且以 fresh `origin/main` 祖先关系、merged PR 或补丁等价证明已入主线，任一项不成立即保留。

## 开发流程

- 提交只包含明确列出的路径，使用 `git commit -- <paths>`；因为并发工作不能夹带其他改动。

- 代码改动前先 `git worktree list` 和读 `docs/dispatch/ACTIVE.md`；只读/调研/纯文档不新建 worktree。`origin/main` 与 ACTIVE 是状态真值，旧文档/会话/feature worktree 不得覆盖。
- 窄范围排查：先读 handoff、目标模块、已有 helper；禁止默认全仓扫描、整段 CI 日志倾倒、重建已有 E2E 脚手架。同一 worktree 的 Maven 目标测试顺序执行。

## UX Flow Gate

低技术素养角色（操作员/仓管/质检员）的 RN 屏幕、或报工/入库/出库/盘点/质检/扫码收货/发货功能，提出方案或实施计划前必须调用 `ux-flow` skill（触发词见 `.agents/skills/ux-flow/SKILL.md`），「UX Flow Analysis」缺失不得进入实施规划。

## 任务卡执行线

需要在 Windows 终端派发独立 Codex 交互会话时，按 `tools/agent-dispatch/README.md` 操作。先登记 ACTIVE 的任务、Owner、Base SHA、范围和验收命令，再投递任务卡。用 `status.ps1` 接手队列，按 `ledger.jsonl` 核对状态变化。执行线提交回执并开 PR，合并由协调者处理。
