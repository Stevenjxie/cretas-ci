# CLAUDE.md

This file provides guidance to Claude Code when working with this repository.

## Project Overview

**白垩纪食品溯源系统 (Cretas Food Traceability System)**

| 组件 | 技术栈 |
|------|--------|
| **后端** | Java 21 + Spring Boot 3.2.12 + PostgreSQL + JPA (Hibernate 6) |
| **前端** | Expo 53+ + TypeScript + React Navigation 7+ |
| **AI服务** | Python + FastAPI + LLM API |

## 端口配置

| Service | Port | URL |
|---------|------|-----|
| React Native | 3010 | `http://localhost:3010` |
| Cretas 后端 (Java) | 10010 / 10020 | prod 蓝绿双槽交替 active；哪槽在跑只看 47 网关 `/www/server/panel/vhost/nginx/_upstream_cretas.conf`，不要写死 10010（139 已于 2026-11-12 停用，网关与 web-admin 都在 47） |
| Python 服务 | 8083 | `http://localhost:8083` |
| Embedding 服务 | 9090 | gRPC |
| Mall 后端 | — | 已停用：2026-07-26 起 Java 已停，centerapi 返回 410，47:8080 无服务（139 已停用）；匿名路由和 Druid 修好前不得重启 |
| PostgreSQL | 5432 | `localhost:5432` |
| Redis | 6379 | `localhost:6379` |
| FRP | 7501 | 内网穿透 |

测试凭证不提交代码仓库：格式见根目录 `.env.test.example`，真值本地配置。

## 常用命令

```bash
cd frontend/CretasFoodTrace && npm start                       # RN 前端 (Expo)
cd backend/java/cretas-api && mvn clean package -DskipTests    # Java 构建
cd backend/python && uvicorn main:app --port 8083              # Python 服务
./scripts/deploy/release-cretas.sh --phase build --base-sha <SHA> --tests '<tests>' --stage-backend YES-STAGE   # 合并【前】在候选树先 build+预传 (硬规则, 2026-09-15); ⛔ 不跑 prewarm(CI 制品车道不通)
./scripts/deploy/release-cretas.sh --phase deploy --base-sha <SHA> --tests '<tests>' --no-prefer-ci-artifact --confirm-prod YES-PROD  # 合并后发布, 命中①则 ≈1 min (详见 /deploy-backend skill)
# 判据: DEPLOY_EXIT=0 且日志里 RELEASE_FINAL_STATUS 恰好 1 次 (不出现本身就是失败信号)
```

API 基础路径：Java `/api/mobile/*`（业务 `/api/mobile/{factoryId}/*`）；Python `/api/smartbi/*`、`/api/efficiency/*` 等（详见 python-services-architecture rule）。

## 核心原则

1. **禁止降级处理** - 不返回假数据，明确显示错误
2. **类型安全** - 避免 `as any`，使用明确类型
3. **统一响应格式** - `{ success, data, message }`
4. **AI 一个入口** - 句意归 LLM 决策模型（决策层），不加句子规则。业务只用 Tool/Skill，禁止创建 IntentHandler。见 [AI 架构规则](.claude/rules/ai-intent-tool-skill-architecture.md)。
5. **阿里云模型** - 不用 qwen3.8-flash 做任何事（线上、评测、批量、看图都算）；只用 A、C 账号控制台里当天还有免费额度的模型（Steve 2026-11-25）。见 [Python 规范](.claude/rules/python-services-architecture.md)。

## 编排/运维 skill（按需加载，`.claude/skills/`）

- `organizer` - 仅用于确需多会话分工、scope 仲裁或统一合并/发布排程；普通任务直接完成，真正委派才读 references/dispatch.md
- `server-operations` - 服务器运维（服务器目录结构/systemd/日志/凭证/部署）
- `contract-drafting` - 对外合同/保密协议/合作方案/排他协议的起草、审计与出包（拍板流程 + 中文合同文字标准 + audit/build 工具）

## 规则（`.claude/rules/`）

**常驻**（每 session 加载）：
- `execution-and-verification.md` - Claude Code / Codex 共用的 DIRECT 默认、按风险验证、证据复用与简短交接；先按此规则确定执行方式
- `standing-authorization-and-visual-acceptance.md` - 🔴 已授权范围内直接做完，⛔ 不要再问「要不要 / 可不可以」，不可逆动作**宣告而非请示**；保留安全与验证门禁；涉及 UI 行为的完成条件须有真实界面、截图和必要对照，验收范围及证据复用见 execution-and-verification.md
- `concurrent-edit-safety.md` - 并发编辑安全（共享文件修改前必读）
- `worktree-and-main-only-deploy.md` - worktree 隔离 + prod 只从 main 部署（发布命令/fastlane 分档/离线部署在 `deploy-backend` skill 的 `references/main-only-deploy-details.md`）
- 🔴 凭证：⛔ 密码/密钥/`.env` 不进代码和 git，一律环境变量注入；真值位置见按路径加载的 `CREDENTIAL-MANAGEMENT.md`
- `measurement-and-wiring.md` - 量对东西 / 接上没有 / 变异打在被守的行为上（硬约束 1–9 + 形态 A–E 判据；全部实测案例在 `docs/rules-casebook/measurement-and-wiring-cases.md`，编号一致）
- 🔴 CI 默认使用 GitHub 托管 runner。仅 [CI runner 路由规则](.claude/rules/ci-runner-routing.md) 登记的作业可使用 `canada-mini`，外部 PR 一律走托管。门禁为 `scripts/tests/test-public-repo-hosted-only.sh`。
- `windows-shell-and-paths.md` - Windows 上 **空格才是根因，中文不是**（实测对照：纯 ASCII 带空格不加引号失败 / 纯中文无空格成功）。新建文件目录不带空格；路径变量一律加引号（`Program Files` 改不掉，PATH 上 26/61 条带空格）；命令发给对的 shell；精确字符不经过 shell
- 🔴 `no-claude-output-in-training.md` - ⛔ Claude 输出不进任何训练/蒸馏/校准数据，不当金标或老师（Steve 2026-12-10）

规则正文统一在 `.claude/rules/`；`.codex/rules/` 同名文件是指针，只有 `ci-runner-routing.md` 保留由脚本钉住的逐字副本。Claude-only organizer 不复制到 Codex；Codex 的执行与子代理边界见 `AGENTS.md`，共同执行/验证原则见 `execution-and-verification.md`。superpowers 插件在本仓库已关闭（`.claude/settings.json`），按本仓库规则执行。

**按路径加载**（`paths:` frontmatter，涉及对应文件时自动加载）：
- `ai-intent-tool-skill-architecture.md` - AI 决策层与 Tool-Skill（`backend/java/**`、`backend/python/**`、`web-admin/src/**`、`frontend/CretasFoodTrace/src/**`）
- `database-entity-sync.md` - PostgreSQL 与 Entity 同步（backend/java）
- `python-services-architecture.md` - Python 统一进程规范（backend/python）
- `python-java-port.md` - Java→Python parity port 12 rules（只在 backend/python/smartbi_compat 加载；案例库 `docs/rules-casebook/python-java-port-cases.md`）
- `coding-conventions.md` - 响应格式/TS 类型/字段命名/JWT（代码目录）
- `fool-proof-design.md` - 防呆设计 5 规则（frontend/web-admin）
- `ai-chat-ui.md` - AI 对话界面：指向唯一标准 `docs/ux/ai-chat-standard.md`（助手全宽无气泡、一线硬约束、遥测不用 `__DEV__` 当开关、只有完成的回答有反馈）
- `playwright-headed-mode.md` - E2E headed 强制（tests）
- `CREDENTIAL-MANAGEMENT.md` - 凭证与环境变量全表（`backend/**`、`**/.env*`、`scripts/deploy/**`、server-operations skill）
- `ci-runner-routing.md` - CI runner 路由全文（`.github/workflows/**`、`tools/ci/**`、`scripts/ci/**`）；与 `.codex/rules/` 同名文件**逐字相同**，闸 `check_shared_agent_rules.py`

## UX Flow Gate（低技术素养用户屏幕）

低技术素养用户（操作员 / 仓管 / 质检员）使用的 RN 屏幕，**提出方案之前先用 `ux-flow` skill 产出「UX Flow Analysis」**，缺失不进入实现。角色 / 路径 / 功能触发词以 `ux-flow` 的 skill description 为唯一清单，不在此重复。

# Compact instructions

压缩摘要必须逐条保留（宁可多保留，不要概括掉）：任务 ID 与目标/完成条件；worktree 路径、分支、HEAD、Base SHA；已开的 PR 号及其 CI 状态、仍在挂的监视与停止条件；合并排队顺序；用户已拍板的决定与原因；待用户裁决的问题；已做完 vs 没做完；下一步第一个动作。organizer 会话另须保留在飞执行会话的 ID 和各自在做什么。

## Documentation

- [PRD-功能与文件映射-v3.0.md](./docs/prd/PRD-功能与文件映射-v3.0.md)
- [PRD-完整业务流程与界面设计-v5.0.md](./docs/prd/PRD-完整业务流程与界面设计-v5.0.md)
