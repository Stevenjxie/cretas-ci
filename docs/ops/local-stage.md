# Windows 本机固定版本 stage

在 B 盘独立工作树根目录运行。需要 PowerShell 7.4+、Java 21、Node、已装后端依赖的 Python、带 pgvector 的 PostgreSQL 17 和本机 Redis 6379（复用逻辑库 15）。按需设置 CRETAS_STAGE_PG_BIN 和 CRETAS_STAGE_PYTHON。保留此工作树，运行期间不要回收。与旧 follow-main 共用端口及互斥锁，避免同时调度。

```powershell
pwsh -NoProfile -File scripts/stage/stage-up.ps1
bash scripts/stage/stage-health.sh
pwsh -NoProfile -File scripts/stage/stage-up.ps1 -Stop
```

启动依次检查制品、端口和提交内存余量（至少 6 GiB），启动 PG 15436、Java 11010（最大堆 1 GiB）、单进程 Python 18083 和 Web 13010。首次建库使用离线目录、迁移和 F006 夹具。重复启动检查已有实例。部分进程故障时先停再启，停止保留库和 Redis。重启 Windows 后手动启动。此配置关闭云模型，不验证向量检索、模型额度或生产业务。

健康检查默认对照本地 build.json，也可附加 `-Sha <完整提交>`。核对进程、端口、健康响应、JAR、Web dist 和 Python 源码摘要，核实两个库和 F006 标记，再经 Web 登录并只读查询规则。0 表示通过，1 表示故障，2 表示无法测量或资源不足。禁止把响应正文、凭证或令牌放进日志。

## 重建

所有路径相对工作树。运行目录 `tmp/stage` 由 Git 忽略，含 control/pgdata、control/*.dpapi、control/runtime.json、logs 和制品。仅本机同一 Windows 用户可解密。先停机，把旧运行目录整体改名留存。回退时停机后换回原目录。首次初始化中断也要保留旧目录后重建。

1. 取已核实的 main SHA。将该提交的 backend/java/cretas-api 与 backend/python/common 一起送到加拿大 mini 的独立临时目录，在前者下使用 JDK 21 和 `MAVEN_OPTS=-Xmx2g mvn -B -Dmaven.test.skip=true package`。核对两端 SHA-256，将唯一 Spring Boot JAR 放在下面解包后的 `tmp/stage/backend/java/cretas-api/target/app.jar`。Windows 不运行 Maven。
2. 用下列命令准备同一 SHA 的源文件和 Web。把旧 stage 离线文件 platform-catalog.json 和 smartbi-legacy-shared-links.sql 放入 logs/baseline。需要沿用测试账户时，将旧 stage 私有 f006.dpapi 放入 control，缺省自动生成。不要复制生产配置。

```powershell
$sha = git rev-parse origin/main
New-Item -ItemType Directory -Force tmp/stage/control,tmp/stage/logs/baseline
. ./scripts/stage/stage-local.ps1
git archive -o tmp/stage/source.tar $sha backend/java/cretas-api backend/python database ops/db-baseline web-admin
tar -xf tmp/stage/source.tar -C tmp/stage
New-Item -ItemType Directory -Force tmp/stage/backend/java/cretas-api/target
$env:npm_config_cache = "$StageRoot/npm-cache"
npm.cmd --prefix "$web" ci --prefer-offline --no-audit --no-fund
npm.cmd --prefix "$web" run build
```

3. 确认每步成功且 JAR 与离线文件就位，运行 `Write-StageJson $receipt (Get-LocalBuild $sha)` 固定摘要，再启动。若健康检查报摘要变化，调查变化来源，禁止直接刷新摘要。

## 本机 stage 的一线 Web 发布前点击检查

保持 CretasLocalStageFollowMain 禁用。更新由 stage 管理人协调独占时段，先核实目标 ci/main 完整 SHA、备份目录和至少 6 GiB 提交余量。按上文「重建」准备制品（示例中的 origin/main 改用核实过的 ci/main），保留旧目录及验收数据。用 stage-up.ps1 启动，在持有运行目录的工作树执行 `bash scripts/stage/stage-health.sh -Sha <完整提交>`，通过后再跑点击检查。换库需先与样本负责人协调，不能在批次中途清库。失败时停新实例，换回旧目录并按旧 SHA 启动复验。

在候选工作树安装 web-admin 依赖和对应的 Playwright Chromium。先用本机 stage 管理脚本启动候选版本，确认 13010 的 `/_stage/health` 返回真实构建提交，Java 11010 就绪，PG 15436 可用。运行机须能用 Git 解析该提交。只在可丢弃的 F006 测试库运行。使用当前 Windows 用户的 stage 私有凭证，PowerShell 示例：

```powershell
$secret = Get-Content -Raw -LiteralPath "$StageControl/f006.dpapi" | ConvertTo-SecureString
$env:STAGE_SMOKE_PASSWORD = [Net.NetworkCredential]::new('', $secret).Password
try { bash scripts/e2e/frontline-click-gate.sh } finally { Remove-Item Env:STAGE_SMOKE_PASSWORD }
```

`$StageControl` 指正在运行的 stage 私有 control 目录。正常预留约一分钟，另计启动和构建。测试通过接口创建独立的 QA-CLICK- 前缀夹具，不重置库。报工抽屉分别检查日期、旧草稿批次下拉、时间选择和正式提交，另从已填时间的草稿独立点击确认。收货使用无订单入库任务。领料界面仅录实拣数量，调拨时系统按 FEFO 自动分批，测试回读来源批次、生产仓批次和签收状态。

退出码 0 表示全部通过，1 表示点击、提交或回读失败，2 表示未测到（版本、服务、登录、夹具等问题）。截图、录像和最新 receipt.json 位于 `~/.cretas/frontline-click/<git rev-parse HEAD:web-admin>/`。在同一用户下用 `bash scripts/e2e/frontline-click-gate.sh --verify` 只核验凭证。

后端相同时可加 `--web-only`，从 HEAD 导出 Web，在 tmp/click-web-* 独立安装、构建后监听 127.0.0.1:13051，实测总计约 4 分 15 秒。进程退出时关闭预览，保留构建目录。用 `--mutation` 只在副本逆向应用 B849 的四个运行文件，预期正式确认与批次选择失败（1）。用 `--unreachable` 检查未监听的 13052（2）。两种对照各写独立 JSON，不能放行。最后无参数复跑共享 stage（0）。

Web 发布默认要求同树绿单。仅当审核后的构建加测试用时超过 15 分钟且能用线上首页摘要匹配部署回执、确认生产、仓储、质检和兼容组件目录均无变化时降为警告。完整重建耗时未确认前保持拦截。紧急发布参数 `--emergency-skip-frontline-click "单行原因"` 必须成功追加到 ~/agent-queue/organizer/release-requests.md。离线验证用 `bash tests/e2e-frontline-click/release-test.sh`。
