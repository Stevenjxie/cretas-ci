# mini 共用槽池切换与恢复

此流程由运维执行。PR #1974 只提供代码和步骤。组织层 runner 隔离是待办（见 security backlog），不阻塞开放新路由。

## 部署步骤

1. **关闭新路由。** 确认仓库变量 `MINI_POOL_V2_ENABLED` 缺失或不等于 `1`。记下旧 `refill.sh`、覆盖文件、槽 1–5 的 LaunchAgent 状态，以及三个标签分别在排队和运行的作业 ID。用完整分页读取仓库的 Actions runs/jobs 和 `actions/runners`，查询失败先停。合并后才读取 main 的工作流定义，旧 run 仍保留原标签。
2. **先验证双标签消费者。** 在开放新路由前，把同一个已审查版本的 `queue-snapshot.sh` 和 `refill.sh` 放到 `~/gh-gate/`，先放 helper，再原子替换 refill。保持其余旧槽接单，在槽 1–3 逐个确认无作业后重启，正在工作的槽等任务完成自行 `exec`。保留旧覆盖配置，避免提前启用槽 4。让预先创建的受控旧标签 Java 作业通过更新后的槽执行。从仓库 `actions/runners` 分页读数核实该槽 `online` 且同时注册 `cretas-mini`、`cretas-mini-pg`、`cretas-mini-fast`。从作业 API 记录实际 `runner_name` 和成功结论，并核对 `MINI_POOL_CAPACITY` 是新的 `时间:可接单槽:空闲槽`。只有启动日志或缓存文件时继续观察。
3. **排空槽 5。** 原子地从 `enabled-slots` 移除 5 并保留已验证的旧标签消费者。核实槽 5 收到停领状态，再等该槽的 `Runner.Listener` 和 `Runner.Worker` 都退出。重复读取完整 `actions/runners` 分页，核实槽 5 没有 `online` 或 `busy` 注册，并回读对应作业结论。任何一个读数缺失或槽 5 仍忙时保持等待。
4. **停止并清理槽 5。** 完成排空后，才 `launchctl bootout` 槽 5，移除它的 LaunchAgent，并按精确 runner ID 清理经复核离线且空闲的槽 5 注册。重新读 launchd、runner 列表与作业状态，确认槽 5 已退出且既有作业完成。如用 `setup.sh` 重装，应先完成上述读数并排空所有会被重启的槽。逐个核对槽 1–4 都已装入 launchd 并使用同一版 refill。撤掉临时覆盖后应白天启用 1–3、夜间启用 1–4。若仍有旧标签排队，必须继续保留它们的消费者。
5. **最后开放新路由。** 确认前四步完成且可信路由已在 main。组织层隔离是待办（见 security backlog），不阻塞开放。先设 `MINI_POOL_V2_ENABLED=0`，用真实同仓多 PR 合并组在 RN、Web、Java 的 hosted `changes` 核验 `GITHUB_TOKEN` 能读取 merge queue，队列条目的 `headCommit` 逐项对应合并组提交链。回读 `verified_merge_group_prs`、合并组 `head` 和 `ROUTE=hosted reason=rollout-disabled`；缺任一读数就保持关闭。探针通过才设 `MINI_POOL_V2_ENABLED=1`。发起受控同仓 PR，空闲时查 `ROUTE=mini`、JIT 注册、作业 API 的实际 `runner_name` 及三条作业的成功结论。复核带 `ci-hosted`、含前序 fork 或成员不可验证的组整组托管，掉线与零空闲槽也走 `ubuntu-latest`，并用受控作业演练 5 分钟恢复、回读托管 `runner_name`。失败时先关闭开关，继续用双标签池完成已排队作业。

回滚时先关闭新路由。等 `cretas-mini` 上正在排队或运行的作业完成，或按下面的恢复步骤改走托管，再恢复只消费旧标签的脚本和槽配置。重新核对两种旧标签均有可用消费者。

## 排队快照的 API 预算

托管路由每次最多读 12 个去重后的活跃 run 和 16 个 REST 页，超限或读数不完整时走托管。三个工作流各自使用该预算，合并组另各查一次 GraphQL。`GITHUB_TOKEN` 的常规 REST 配额为每仓每小时 1,000 次。

槽端独立使用每轮 16 页预算。GitHub 的作业列表只支持按 run 查询。槽端读完活跃 run 列表后逐个查作业，找到首个经完整分页确认的 mini 待领作业列表就返回该批数量。超出当轮预算或分页校验失败时，本轮拒领，缓存游标让下轮可以继续检查其他 run。四槽共用 20 秒缓存，常态最多 180 次刷新和 2,880 个 REST 页每小时。心跳、JIT 注册和清理共用 rex PAT 每小时 5,000 次的余额。[GitHub 作业列表](https://docs.github.com/en/rest/actions/workflow-jobs#list-jobs-for-a-workflow-run) · [GitHub Actions API 配额](https://docs.github.com/en/actions/reference/limits#commonly-hit-dependent-service-limits)

## CI-MINI-QUEUE-FIX 上线与回滚

1. 保持 `MINI_POOL_V2_ENABLED=0`。独立审查、CI 通过并合并后，从已抓取的 `origin/main` 取已审查版本。用合并队列第 2 位或之后的同仓组验 Java、RN、Web 的 hosted `changes`。记录 `trusted_main`、从该提交经 first-parent 到组 head 的所有 `verified_merge_group_prs`，及 `ROUTE=hosted reason=rollout-disabled`。
2. 从已审查提交导出 `scripts/ci/canada-mini-gate/queue-snapshot.sh`、`scripts/ci/canada-mini-gate/refill.sh` 到本地 staging 目录，执行 `shasum -a 256 queue-snapshot.sh refill.sh > SHA256SUMS`。对照 PR 回执中的候选哈希，合并时这两个文件的字节若有变化，重新审查后再生成清单。
3. 在 mini 的 `~/gh-gate` 下建带提交 SHA 的独立 staging 目录，以该路径替换下面的 `<sha>-stage` 后执行 `scp queue-snapshot.sh refill.sh SHA256SUMS canada-mini:gh-gate/<sha>-stage/`。在远端 staging 目录执行 `shasum -a 256 -c SHA256SUMS`。用 `cp -p` 备份运行中的两个脚本，记录哈希、属主和模式。以运行脚本的属主准备 staging 文件，设 refill 的模式为 `0755`，helper 沿用现有模式。回读属主与模式后在同一文件系统内依次原子替换 helper、refill。保持现有槽配置，待各槽的作业完成后逐槽重启空闲的 LaunchAgent `com.cretas.gh-gate-<N>`，确认均重新运行。忙槽可等作业完成后自行 `exec` 新版。
4. 比对远端已安装脚本的 SHA-256，核对 launchd、两次递增的容量心跳和槽日志。开关继续保持 `0`，恢复开放须按上方第 5 步另行验收。
5. 回滚先确认开关为 `0`，排空已派发作业或按下节转托管。按备份哈希检查并原子恢复 `refill.sh`、`queue-snapshot.sh`，回读属主、模式和哈希。逐槽重启空闲槽，确认 launchd 和容量心跳。仓库侧通过 PR 回退本修复，保持开关为 `0`。

## 已派给 mini 的作业恢复

以下恢复步骤适用于使用新路由的 run。切换前创建的 run 按部署步骤用旧标签消费者排空。`runs-on` 在派发后固定。值班从首次确认目标 mini 作业为 `queued` 开始计时，**5 分钟**仍未被接单就启动托管恢复。发生在合并队列时，同时以队列的检查超时为上限，留出重新入队窗口。用 `gh run view <run-id> --json status,headSha` 核对 run，并分页读作业 API 的 `id`、`labels`、`status` 和 `runner_name`。

- **普通 PR**：加 `ci-hosted` 标签。RN、Web、Java 会为同一 PR 创建托管 run 并取代等待的旧 run。`java-full-ready` 同样触发三条工作流，只有 Java 启用全量门禁。成功判为无相关路径时，必需检查仍登记标准名称，跳过测试步骤。无关标签跳过作业，使用独立并发组。标签已经存在或新 run 未创建时，走下面同 SHA 重跑流程。
- **仍在队列中的合并组，或普通 PR 的备用路径**：用 `gh run cancel <run-id>` 取消受影响的 run，等待它进入 `completed`，再 `gh run rerun <run-id>` 重跑完整工作流（包括 `changes`）。核对 `run_attempt > 1`、等于原值的 `head_sha` 和对应作业的 `runner_name`。开关仍开时路由日志应有 `ROUTE=hosted reason=retry-hosted`，已关时路由步骤可以跳过。只重跑失败作业时，即使保留了首次 `changes` 的 mini 输出，作业也由当前 attempt 直接转托管。完整重跑会刷新 `changes` 输出。
- **组 SHA 已过期或 GitHub 拒绝重跑**：对仍需要合入的 PR 先加 `ci-hosted`，再由维护者重新入队。确认新合并组 SHA 已生成。含该 PR 或成员无法核对的整组走托管，回读三个工作流的作业状态及 runner；所需检查保持有效。

这是值班恢复流程。五分钟是发起恢复的门槛，托管排队时间由 GitHub 决定。修改仓库变量及标签前已创建的 run 保留原快照，须按上述流程启动新 attempt 或新 run。

## 备用仓库共用槽池（BACKUP-MINI-RUNNER-1128）

2026-11-28 原仓库账号被封，备用私有仓库 `Stevenjxie/cretas` 也用同一组 4 个槽，每个槽同一时刻只跑一个 runner，所以两边加起来也不超过 4 个。仓库清单在 mini 的 `~/gh-gate/repos`，每行写 `<仓库> <GH_CONFIG_DIR|-> <镜像> <镜像拉取URL> <私钥|->`，按行序优先接单。文件不存在时只服务原仓库。备用仓库用 rex 的独立 gh 配置目录 `~/gh-gate/gh-stevenjxie` 注册 JIT runner、写容量心跳。镜像 `~ghgate/mirror/cretas-backup.git` 用只读 deploy key `~ghgate/.ssh/backup_deploy_ed25519` 经 `ssh.github.com:443` 拉取。合并组清理只对原仓库做。撤销方法：删掉 `repos` 里的备用仓库那一行，下一单起就生效；然后删除 gh 配置目录，在备用仓库删掉 deploy key 和 `MINI_POOL_V2_ENABLED`。

## 全部作业上 mini 开关（CI_RUNNER_ALL_MINI，备用仓库）

托管分钟用完时用。定义在 `scripts/ci/switch_ci_runner.py` 的 `ALL_MINI_*`，闸是 `scripts/tests/test-public-repo-hosted-only.sh`。

- 打开：`GH_TOKEN=$(gh auth token -u Stevenjxie) gh variable set CI_RUNNER_ALL_MINI --repo Stevenjxie/cretas --body 1`。之后新建的 run 里，9 个 PR 工作流的全部作业都派到 `cretas-mini`；已在排队的 run 不变（`vars` 在 run 创建时取快照），要重新 push 或关开 PR 才会按新值派。
- 关闭：`gh variable delete CI_RUNNER_ALL_MINI --repo Stevenjxie/cretas`（或设为 0）。默认就是关。
- Java 两组重分片常开：`gh variable set CI_RUNNER_JAVA_MINI --repo Stevenjxie/cretas --body 1`（备用仓库一直开着）。只作用于 `java-gate-pr.yml` 的 `fast-contracts-shard`、`postgres-reversal-concurrency-shard`，其余作业仍看 `CI_RUNNER_ALL_MINI`。原因：私有仓库托管机内存不够跑 Java Gate（#2877）。原仓库不设。
- fresh-db 专用 Linux runner（`CI_RUNNER_FRESHDB_LINUX=1`，备用仓库一直开着，2026-11-29）：只作用于 `fresh-db-progress.yml` 的 `progress`。落点是 rex 的 colima `ci` 虚拟机（`~/.colima/ci/colima.yaml`，cpu 4 / memory 10，`mounts` 只挂空目录 `/Users/Shared/cretas-freshdb-mnt` 只读；改前备份 `colima.yaml.bak-20261129-freshdb`），由 LaunchAgent `~/Library/LaunchAgents/com.cretas.colima-ci-freshdb.plist`（`colima start ci --foreground`，KeepAlive）常驻；虚拟机里用户 `ghrunner`（docker 组）下的 `~/actions-runner`，名 `canada-freshdb`，标签只有 `cretas-freshdb-linux`（`--no-default-labels`），systemd 服务。不占 mini 的 4 个槽。内存预算：64GB 机器，4 槽 Java 并发 + rex 的 llama-server 时实测可用最低约 21GB，虚拟机 10GiB 后余约 11GB。撤销：删变量 → `launchctl bootout gui/501/com.cretas.colima-ci-freshdb` → `colima stop ci` → 在备用仓库 Settings 删 runner。
- 槽数不变（最多 4），一个 PR 约 40 个作业会排长队，这是接受的代价。refill 要数到这些作业：`~/gh-gate/repos` 备用仓库那一行第 6 列列全这 9 个工作流（逗号分隔）。
- mini 上要有：`/Users/Shared/cretas-pg13`（`build-pg13.sh` 以 rex 构建，PostgreSQL 13.23 + pgvector 0.8.7）；brew 的 `redis`；`/Users/ghgate/gnu-timeout/timeout`（只这一个 GNU 命令，`setup.sh` 建，refill 写进 runner 的 `.path`）。
- 核验：作业日志里 `runner_name` 为 `canada-mini-gate-*`；PG13 作业有 `READING: PG13_LOCAL port=`，pytest 作业有 `READING: REDIS_LOCAL port=`。
- 不在开关内（额度用完时仍会失败）：fresh-db-progress（要 Linux + Docker daemon，mini 没有；备用仓库上由上面的 `CI_RUNNER_FRESHDB_LINUX` 接走）；ops-script-tests（测 Linux 服务器脚本，按 bash 5 + GNU 工具写，mini 上 18+ 条红）；只在 push / 定时触发的工作流，jpa-gate-main、maven-cache-warm、tool-inventory-gate、web-dist，以及各定时任务。
