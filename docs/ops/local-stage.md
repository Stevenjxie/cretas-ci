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
