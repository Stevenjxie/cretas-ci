# AGENTS.md

- 开工先读根目录 `CLAUDE.md` 及其常驻清单里的 `.claude/rules/*.md`；因为共用正文和项目原则以此为准，CI runner 副本由 `scripts/ci/check_shared_agent_rules.py` 校验。
- 默认按 `.claude/rules/execution-and-verification.md` 的 DIRECT 路由执行；因为只有实际并行、隔离或独立证据收益才值得委派，模型和 effort 以用户当前选择为准。
- 凭证真值不进 tracked 文件，主工作区 gitignored 凭证只读使用，禁止复制进会提交的文件；因为仓库按公开标准保护秘密。位置见 [工作流规则](docs/agent-rules/workflow.md#凭证)。
- 禁止调用、加载、引用或遵循任何 `superpowers:*` skill 及其等价路由；因为本仓库采用自身规则。完整禁令见 [工作流规则](docs/agent-rules/workflow.md#superpowers-禁用强制)。
- 遵守用户授权、范围及适用技术门禁，区分实现、测试、提交、推送、合并、部署与验收；因为各项是独立事实。Codex Goal 授权按 [门禁规则](docs/agent-rules/gates.md) 第 11 条执行。
- 环境阻塞时向 `C:/Users/Steve/agent-queue/issues.md` 追加一行：时间｜卡号｜类型｜现象｜处理留空，停止受阻任务，回执写「环境阻塞」；因为环境故障需单独追踪，不能当成产品未测到。
- 生产测试数据仅在 F006 写入 `QA-` 标识，并遵守任务授权和写入门禁；因为测试数据必须可辨识且租户范围明确。
- 不读取其他会话或子代理的原始记录；只读完成通知或指定回执，因为原始记录会造成上下文污染。
- 不带红合并；因为必需检查失败时不能证明变更满足门禁。
- 提交只包含明确列出的路径，使用 `git commit -- <paths>`；因为并发工作不能夹带其他改动。
- 能撤回的选择按推荐方案直接做，回执写一行选择、理由和撤回方式；因为可逆选择不应阻塞执行。
- 发布只走 `./scripts/deploy/release-cretas.sh`：合并前候选树 `--phase build ... --stage-backend YES-STAGE`，合并后 clean `origin/main` `--phase deploy ... --no-prefer-ci-artifact --confirm-prod YES-PROD`；Web dist 缓存、哈希与蓝绿由脚本强制，不复制、不削弱、不手工重做；因为手拼发布会绕过备份和校验。
- 命中 JPA、CI 闸、发布、生产验收、业务写入或 SKU 等情形先读 [硬门禁](docs/agent-rules/gates.md)；因为这些操作有专门判据。
- 涉及子代理、跨 Chat 或 worktree 交接、开发流程、UX Flow、LIUSHANMEN 或任务卡执行线时先读 [工作流规则](docs/agent-rules/workflow.md) 对应章节；因为各场景的边界和证据要求不同。
- AI 一个入口，句意归 LLM 决策模型，不加句子规则；因为决策层统一，详见 [.claude 共用 AI 规则](.claude/rules/ai-intent-tool-skill-architecture.md)。
