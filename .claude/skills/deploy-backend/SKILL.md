---
name: deploy-backend
description: 全栈部署工作流。当用户说"部署"、"deploy"、"发布"、"上线"、"回滚"时触发。Java 后端 / Python 服务 / Web 前端的统一发布入口、单组件入口、成败判据与逃生路。
---

# 部署

prod 只从 clean 且 `HEAD == origin/main` 的树部署，原因见 `.claude/rules/worktree-and-main-only-deploy.md`；合入通道分档、完整发布命令、部署后核对、GitHub 不可用时的离线协议见 `references/main-only-deploy-details.md`。常规部署验证绿就部，不再请示（Steve 2026-08-21）；判据照常一条不省。服务器上的东西放在哪、怎么查，见 `server-operations` skill。

## 统一发布入口（Java / Web）

先 build 再合并（Steve 2026-09-15）。唯一一次构建放在合并之前，合并后的发布窗口只剩约 1 分钟，main 在这期间被别人推进而让发布作废的机会就小很多。

```bash
# build 阶段：合并前，在干净的已审查候选 worktree（HEAD = PR head）。构建 + 把 Java 制品预传到服务器缓存，
# 不安装、不重启、不切流。manifest 按 backend/java/cretas-api 的 git tree hash 记账。
./scripts/deploy/release-cretas.sh --phase build --base-sha '<dispatch Base SHA>' --tests '<Maven 选择器>' --stage-backend YES-STAGE
# deploy 阶段：合并后立刻，在 clean 的 origin/main 检出点。命中 build 阶段的 manifest ⇒ build=reused、零 Maven、零上传，≈1 min
./scripts/deploy/release-cretas.sh --phase deploy --base-sha '<Base SHA>' --tests '<同上选择器>' --no-prefer-ci-artifact --confirm-prod YES-PROD
```

不跑 `prewarm-main-artifact.sh`，也不打开 `--prefer-ci-artifact`：CI 制品车道在本组织不通（制品存储配额满、私有仓无 attestation），等它只会白等几分钟再回落本地构建。来历见 `references/lock-and-history.md`。

合并别人的 PR（本机没建过那棵树）时，在合并后的 main 上先跑 build 阶段再跑 deploy 阶段。

### 远程构建车道：`--remote-build canada-mini`（2026-11-18）

Windows 同时跑多路 Maven 会把桌面应用拖死（11-18 凌晨 6 路 × 2GB）。给 build 阶段加 `--remote-build canada-mini`，只把 Maven 那一步搬到 mini（M4 Pro / 64GB，热构建 `-DskipTests` 69s；Windows 发布期同类构建 506–805s），JAR 按 rsync 差量取回（186MB 实传约 30MB，约 9s），manifest、stage、validate、deploy 和 `RELEASE_FINAL_STATUS` 判据一行不变。manifest 里 `maven_command` 以 `remote:canada-mini` 开头，`jdk_*` 记 mini 的 Zulu 21.0.10。

- 候选提交必须已推到 origin（mini 按 SHA 从 GitHub 取，并核对 backend tree hash 与本机一致）。
- mini 拒绝时明确失败、不回退本机 Maven：北京时间 23:30–00:30（黑湖夜间 27B 模型加载）、`memory_pressure` 空闲 < 25% 或读不到、已有一个远程构建在跑。等一会儿重跑，或去掉 `--remote-build`。
- mini 有人在用桌面：worker 只用 `~/Tools/jdk21` 绝对路径（⛔ 不碰 `/usr/bin/java` stub，会弹安装框），`nice 10`、Maven `-Xmx4g`、测试 fork `-Xmx3g`，不调用任何 GUI。
- mini 环境：JDK `~/Tools/jdk21`、Maven `~/Tools/maven`（3.9.9）、仓库 `~/cretas-build/repo`（blobless + sparse）、Maven settings `~/cretas-build/maven-settings.xml`（阿里云镜像）、日志 `~/cretas-build/logs/`。
- 默认仍由 Windows stage 到 47（rsync 差量约 20MB，8–10MB/s）。`CRETAS_REMOTE_BUILD_STAGE_FROM_REMOTE=1` 可改为 mini 直传 47，但 mini→47 实测约 6MB/s 且只能整包（186MB ≈ 31s），通常更慢。
- mini 的部署密钥 `~/.ssh/cretas_remote_build_47_ed25519`（不进 git）在 47 `/root/.ssh/authorized_keys` 里是 `restrict,command="/usr/local/sbin/cretas-stage-receive"`：拿不到 shell / pty / 端口转发，只能 `has` / `stage`（字节数 + sha256 + `unzip -tqq` 后 0444 原子落 `release-cache/sha256/`）/ `bench`。接收端源码 `scripts/deploy/ecs/cretas-stage-receive`，由 `install-server-scripts.sh` 管。

复用条件，三条同时成立才 `reused`；任一不成立就回退本地 Maven（≈4 min），脚本会明说 `RELEASE_BUILD_MODE=java-fallback`：

1. 合并后 `origin/main:backend/java/cretas-api` 的 tree hash 等于 build 阶段时的 tree hash，也就是 build 到合并之间没有别的后端改动落 main。合并前 `git fetch && git log --oneline <base>..origin/main -- backend/java/cretas-api` 为空即可；不为空就在合并后的 main 上重跑 build 阶段。
2. 两个阶段的 `--tests` 选择器完全一致。
3. 本机 `~/.cache/cretas/java-deploy/current/release-jar.manifest` 没被别的树的 build 覆盖。并发发布线各用各的 `CRETAS_JAVA_RELEASE_MANIFEST`。

判据：`DEPLOY_EXIT=0` 且日志里 `RELEASE_FINAL_STATUS` 恰好 1 次，值是 `deployed` 或 `no-op`。失败时入口也会打 `RELEASE_FINAL_STATUS=failed`，所以出现不等于成功；完全不出现同样是失败（进程被杀或参数错误）。后台任务通知里的 exit code 不可信。

- 回退构建期间 main 前进：入口自动前进到新 main 并重新执行（最多 `CRETAS_RELEASE_DRIFT_RETRIES` 次，默认 2）。超出预算或本次提交不在新 main 里时打 `ERROR` 和 `RELEASE_FINAL_STATUS=failed`，回执 `deploy_mode=none`；处理是 `git fetch && git checkout --detach origin/main` 后重跑。manifest 校验失败的原因看 `JAVA_MANIFEST_INVALID` / `WEB_MANIFEST_INVALID reason=` 那一行。
- 回执里 `build="reused"` / `java_build=0` / `build_count=0` 是正常成功。deploy 阶段的 validate 不比对测试选择器，要审计选择器看 manifest 的 `target_tests`。

部署后按 `.claude/rules/execution-and-verification.md` 与 measurement-and-wiring 硬约束 2：入口已运行 `verify-release.sh` 并记录真实 upstream / systemd / 直连健康 / Web 四方哈希，完整成功回执覆盖的项不重复手查或 grep。组件未覆盖、回执缺失/失败或状态改变时，用 `./scripts/deploy/verify-release.sh --target backend|web-admin|all --env prod` 补缺失证据。业务路径仅在当前任务授权和完成条件要求时真跑，不能用服务健康代替业务/UI 验收；纯 Python 仍需其专用发布与验证入口。

## 蓝绿 / 锁 / 并行

- prod Java 在 `10010` / `10020` 之间交替 active，部署或核对前先读网关 upstream，不要假设哪一槽长期停用。命令和坑见 `server-operations` 的「蓝绿双槽」一节。
- `deploy-backend.sh` 的 idle readiness 三态（空串是 ssh 断线没量到，不是挂了）见 `references/main-only-deploy-details.md`。
- 三把本机锁 `cretas-release` / `cretas-backend-deploy` / `cretas-web-admin-deploy`。被拒时拒绝信息会区分「真并发」和「孤儿子进程按着锁」，处置步骤见 `references/lock-and-history.md`。不要 `rm` 锁文件：flock 模式下那只会造出第二把互不可见的锁。
- 默认串行；只有显式 `--parallel-if-independent YES-INDEPENDENT-SERVICES`，且迁移 / Entity / Security / 跨端契约风险检测全部未命中时才并行。

## 单组件 / 排查入口

| 目标 | 命令 | 备注 |
|---|---|---|
| Java | `./scripts/deploy/deploy-backend.sh --env prod`（`--rollback` 回滚最近备份） | Maven 打包 → rsync（scp 兜底）→ 备份 → 蓝绿 → 健康检查。本地 `cretas-backend-system-1.0.0.jar`，服务器 `aims-0.0.1-SNAPSHOT.jar`；服务器默认 javac 是 17，JAVA_HOME 要显式指 Dragonwell 21 |
| Python | `./scripts/deploy/deploy-smartbi-python.sh --env prod` | rsync 增量 → `pip install` → migration runner（失败即 ABORT、不重启）→ 重启 → `curl :8083/health`。不覆盖服务器 `.env`；smartbi schema 变更规则见 `server-operations` |
| Web | `./scripts/deploy/deploy-web-admin.sh --env prod` | web-admin 在 47（`/www/wwwroot/web-admin/`，备份在 `/www/wwwroot/web-admin-backups/`）；139 已于 2026-11-12 停用，网关与 web 并入 47。npm build → tar+scp 原子替换，避免新旧 chunk 混合；手动 scp dist 会丢权限变 403，也容易传错服务器；nginx 无需重启 |
| mock-platform | `./scripts/deploy/deploy-mock-platform.sh` | ⚠️ 当前无处可部署：脚本目标是 139，139 已于 2026-11-12 停用；脚本写明模拟器绝不上 47（会破坏我们自己的系统），要用先另定一台机器 |
| 只重启 | `ssh root@47.100.235.168 "systemctl restart cretas-python"` | 只用于故障处置，先确认 active 槽 |

不要手拼 rsync / ssh 部署：那会绕过备份、蓝绿切流和健康检查。test 环境 2026-07-13 已下线（`--env test` / 10011 / 8084 不可用；脚本若打印「防御 ping test 异常」可忽略）。

## 本地开发

本地后端用 `mvn spring-boot:run`，不用 `java -jar`：fat jar 会被 mmap 锁住，之后 `mvn package` 的 repackage 无法 rename，deploy 失败。

```bash
cd backend/java/cretas-api && DB_PASSWORD="$DB_PASSWORD" POSTGRES_SMARTBI_PASSWORD="$POSTGRES_SMARTBI_PASSWORD" \
JAVA_HOME="C:/Program Files/Zulu/zulu-21" SPRING_PROFILES_ACTIVE=pg,dev SPRING_JPA_HIBERNATE_DDL_AUTO=none \
SPRING_DATASOURCE_URL="jdbc:postgresql://localhost:5432/cretas_db?sslmode=disable" SERVER_PORT=10010 \
./mvnw.cmd spring-boot:run -Dmaven.test.skip=true -Dspring-boot.run.jvmArguments="-Xms512m -Xmx1280m"
```

## 部署失败排查

| 症状 | 处理 |
|---|---|
| 健康检查超时 | Spring Boot 冷启动慢，等 60s 重试 |
| JAR 上传 MD5 不匹配 | 网络不稳，重跑 `deploy-backend.sh` |
| 服务起不来 / 500 / 白屏 | 按 `server-operations` 的「故障排查」表查日志 |
