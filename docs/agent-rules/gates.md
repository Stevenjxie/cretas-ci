# 按情形适用的硬门禁

以下为搬迁前 AGENTS.md 原文；命中对应情形时执行。

## 合并

- 不带红合并；因为必需检查失败时不能证明变更满足门禁。

## 发布

- 发布只走 `./scripts/deploy/release-cretas.sh`：合并前候选树 `--phase build ... --stage-backend YES-STAGE`，合并后 clean `origin/main` `--phase deploy ... --no-prefer-ci-artifact --confirm-prod YES-PROD`；Web dist 缓存、哈希与蓝绿由脚本强制，不复制、不削弱、不手工重做；因为手拼发布会绕过备份和校验。

发布细则见下方硬门禁第 3–7 条。

## 硬门禁摘要（全文与判据在 `docs/ops/codex-agents-reference.md`）

1. **JPA 门禁**：改 Repository 方法、`@Query`/JPQL/HQL、Entity 字段或枚举映射，必须新增或更新真实 JPA Context 测试（优先 `*RepositoryQueryValidationTest`）并通过；Mockito、纯编译、`-DskipTests` 不算。CI `JPA repository query startup gate` 必须完成并通过才可合并；基础设施异常无法完成时，须同一 commit 本地跑等价真实 JPA Context 测试取得成功证据，否则不得绕过。
2. **闸的命名**：新写的闸必须以 `*ContractTest` 或 `*StartupGuardTest` 结尾，否则只被编译不被执行（`GateSelectorCoverageContractTest` 钉住）。说「进 CI 了」前先找到执行它的 `run:` 行及其 `if:`/触发事件。
3. **发布**：统一入口 `./scripts/deploy/release-cretas.sh`。预期合并后立即部署时，合并前在候选 worktree 跑 `--phase build --base-sha '<dispatch Base SHA>' --tests '<tests>' --stage-backend YES-STAGE`；合并后在 clean exact `origin/main` 跑 `--phase deploy --tests '<同一选择器>' --no-prefer-ci-artifact --confirm-prod YES-PROD`。⛔ 不跑 `prewarm-main-artifact.sh`（CI 制品车道不通）。成败判据只看 `DEPLOY_EXIT=0` 且 `RELEASE_FINAL_STATUS` 恰好出现 1 次。发布期间不合入无关 PR。
4. **不要手工拼发布**：manifest / tree-cache 复用、SHA-256 与 JAR 完整性、exact-main 复检、Web dist 缓存与四方哈希、蓝绿切流观察与自动回滚都由脚本强制：不复制、不削弱、不手工重做。单组件脚本只作排查入口；缓存/校验失败只回退一次本地构建，不 retry；并行发布仅限两侧顺序任意切换都 API 兼容的独立发布，且显式 `--parallel-if-independent YES-INDEPENDENT-SERVICES`；跨端接口、迁移、认证契约串行。
5. **蓝绿槽位**：检查/部署前读 139 网关真实 upstream（`_upstream_cretas.conf`），禁止按固定槽位判断 active；相同制品 no-op 仍要读 upstream 并验证 systemd 与健康。
6. **部署锁**：⛔ 任何情况下都不 `rm` 锁文件（造出第二把互不可见的锁）。被拒时区分真并发（等）与孤儿子进程占 fd 200（按拒绝信息复核 PID 后 kill），详见 `.claude/skills/deploy-backend/references/lock-and-history.md`。
7. **证据复用**：`verify-release.sh` 回执完整成功时，不重复手工 upstream/systemd/健康/Web 哈希检查，只补回执未覆盖的任务特有断言；不得以脚本退出码替代真实线上验证。
8. **无 PR 快速通道**：PR 是默认；仅用户明确要求直发 main、单协调者、clean `codex/*` worktree、已完成 scope 审查与目标验证时才用 `scripts/deploy/publish-main-fastlane.sh`；非 docs 批次必须传准确 `--task-id`；任一门禁失败回退一次 PR，禁止 force push，不手工绕过；高风险 scope 默认仍走 PR。
9. **生产 Web 只读验收入口**：`scripts/e2e/production-readonly/cli-runner.mjs --production-readonly`（headed）；内置用 `--scenario`，仓库外卡片用 `--scenario-file`（id：`card-...-readonly`），配 `--viewport`。Playwright MCP 安全 UI 登录时以 filename 加载 `scripts/e2e/production-readonly/mcp-entry.js`。二者共享 before-send mutation guard 与证据 schema，同次复用干净 UI 登录会话。禁止绕过 runner 起浏览器（`chromium.launch` / 第二浏览器）、卡片另起 Node HTTP 请求、复用历史 storageState、以 `.mcp.json` 推断工具可用性；写测试（`nonprod-business-flow-audit.mjs`）仅用于显式测试环境且拒绝生产 host。通过条件同时要求 `actualBusinessWrites == 0` 且 blocked mutation attempts 为 0。F006 写入（含 AI 对话/确认卡）不走 runner，按 e2e-web-admin §F006 做。
10. **F006 生产业务写入特例**：定义以 `.agents/skills/e2e-web-admin/SKILL.md` §F006 Production-Write Exception 为唯一真值：用户在当前任务点名的 F006 数据变更即为对应范围的写入授权；首次写入前证明 `factoryUser.factoryId == 'F006'`，路径、payload、目标实体、写后回读与 SQL 谓词全部限定 F006，先计数并记录实际 ID/行数；租户不一致、缺 factory scope、跨租户级联或命中共享/全局记录时发送前停止。迁移、权限/Security、全局配置、批量破坏性操作另需授权。非 F006 租户按常设授权（`.claude/rules/standing-authorization-and-visual-acceptance.md`）：任务点名即授权，判据同上；任务未点名的租户生产业务写入为 0；只读 harness 无论哪个租户都保持零写入，⛔ 不把 F006 mutation 加进只读白名单。
11. **Goal 授权**：用户明确创建、确认或要求继续的 Codex Goal 是该任务在本仓库内的最高授权来源，逐批/逐 SHA 再确认的规则不得缩小它；Goal 含合并/发布/部署后验收时，通过适用技术门禁后可连续合并、传 `--confirm-prod YES-PROD`、部署、回归和必要回滚，无需再问。Goal 暂停时不得后台继续；授权只覆盖 Goal 写明的业务、租户、环境，确认口令与技术门禁不得绕过。
12. **问题前移**：SKU、Workflow、报工单位或历史快照改动，合并前必须覆盖生产形态数据（旧 `g/box/case`、中文基本单位、多包装规格）。
