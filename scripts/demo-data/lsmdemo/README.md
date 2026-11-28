# LSMDEMO 数据重整第一阶段

本目录用于 LSMDEMO-DATA-1127。业务日期窗口为 2026-06-01 至 2026-11-27。第二阶段的审批、期间、端到端写入和业务表回滚验证由后续任务管理。

## 捕获和归档

先用生产统一登录以及 `/auth/me` 核对 `lsmdemo_admin` 和 `LSMDEMO`。使用服务器现有 PostgreSQL 本机连接。预检在两库运行 `capture.sql`，缺省及 `-v commit_snapshot=0` 都会回滚。脚本检查实际连接、角色、DDL 触发器、默认 ACL 和跨厂关联。出现跨租户异常时保留日志并停止。

```bash
# 47 主机，根用户。脚本从本任务专用目录运行。
bash backup.sh --tenant-proof-LSMDEMO
bash restore-drill.sh --rollback
```

备份目录为 `/www/wwwroot/cretas/backups/lsmdemo_rebuild_20261127`。每库分别在一致性事务里捕获到同名 schema。源为应用使用的 `public` 表，包含零行表。一般表使用 `factory_id = 'LSMDEMO'`。工厂根、明确的 `tenant_id` 表、双端均为本厂的调拨和子表使用脚本中的明确归属条件。归档通过 `pg_dump -Fc` 读取这一快照 schema。保留物理行、软删和零行表，清单逐表列所有权和行数。在目录内运行 `sha256sum -c SHA256SUMS` 校验归档和清单。

两个数据库各自提交。如果发生中断，保留已经生成的目录、schema 和日志。逐库确认以下状态后继续对应步骤。

1. schema 不存在且未完成该库捕获时，先重跑该库回滚预检。再次捕获时只使用该库的明确连接和 `-v commit_snapshot=1`，输出暂存 CSV，提交成功后移到正式清单。
2. schema 已存在时，通过其 `_snapshot_manifest` 回读逐表清单，核对现有 CSV。缺归档或截断的归档应从这一 schema 用同样的 `pg_dump` 命令生成新暂存文件，验证后发布。保留旧文件作为诊断记录。
3. 两库都齐全后，计算四个文件的 SHA-256、核对 archive TOC 中的唯一 schema 及表数量，然后从文件做回滚演练。目录和归档仅供 root 读取。

归档恢复演练在每个数据库事务内临时改名原快照 schema，重放文件并逐表比较记录及重复次数，随后固定执行 `ROLLBACK`。检查日志中的 `RESTORE_VERIFIED` 和 `ROLLBACK_VERIFIED`。实际业务表的原位恢复需另在隔离库完成外键、逻辑关联、账务、库存和副作用验证。

`inventory.sql`、`anomalies.sql` 读快照并输出聚合。主库才执行 `anomalies.sql`。`references.sql` 以租户快照中的关联键反查当前应用父表，只输出未匹配的约束名和数量。名称命中是候选筛选，清理仍需使用依赖闭包和明确 ID。

## 请求预览

```bash
python3 preview.py --dry-run --day 2026-10-21 --master /private/verified-master.json
```

输入包含实时核对过的 `factoryId`、`supplierId`、`customerId`、`rawWarehouseId`、`productId`、`materialId`、`packagingId`、`workflowRevisionId`。预览 SKU 对应 250 g／盒的已发布六步工艺。销售及采购价格是计划假设。请求和日期 SQL 都输出成 JSON Lines，带状态前提以及由真实 API 响应填充的占位符。程序只在本地渲染请求预览。生产业务写入以当期任务卡的试点判据为准。

## 第 2 阶段生产预检

从本目录执行以下预检。登录密码经 `LSMDEMO_PREFLIGHT_PASSWORD` 由本地私有凭证注入。

```bash
python3 p2-preflight.py live-jar
python3 p2-preflight.py api
ssh -o BatchMode=yes root@47.100.235.168 'sudo -u postgres psql -X -q -d cretas_prod_db -f -' < p2-preflight.sql
ssh -o BatchMode=yes root@47.100.235.168 'sudo -u postgres psql -X -q -d smartbi_prod_db -f -' < p2-preflight.sql
```

预检按实际网关槽位读取运行中 JVM 持有的 JAR，用本机 `javap` 核对发运应收、收货应付、凭证取日。API 探针登录后复核 LSMDEMO 身份，只发固定 GET。两库读数分别在只读一致性事务内取样。月度发运额取单头，已按实发挂账的应收另按发运月和交易月展示，便于识别月份差异。金额对账仍需按实际税率和折扣计算。

2026-11-27 预检确认，两个凭证生成器可继承源订单日期，发运和收货触发的应收、应付交易却以服务器当天入账。追溯到发运单可以确认金额来源，按交易日期取数的往来对账仍归入执行月。P2 在 2026-06-02 生产试点前停止，恢复执行依赖受支持的历史挂账路径与同月对账验证。会计期间操作和造数待此条件满足后执行。

## P2R 续跑预检

P2R 允许将本轮新建记录的系统派生日期移到来源单据的业务日期。对账仍使用原批准的业务 API、同租户及新建 ID 白名单和原审计时间保留规则。

```bash
python3 p2r-readiness.py api
python3 p2r-readiness.py cold-chain-artifact
ssh -o BatchMode=yes root@47.100.235.168 'sudo -u postgres psql -X -q -d cretas_prod_db -f -' < p2r-readiness.sql
```

API 探针用 `/auth/me` 核对同一会话的工厂成员身份，读取 SmartBI ETL 状态、冷链设备和告警。制品探针从运行中的 Java JAR 读出冷链接口映射和告警扫描时间条件。SQL 在只读事务中统计现有冷链覆盖，并以销售单为键检查一笔已发运与一笔旧应收的金额和月份。

续跑预检发现，冷链页面接口可读取告警和设备，现有写入接口承接告警挂起和设备库位变更。运行中的告警扫描只取最近的读数。方案要求通过产品入口或正式导入补历史温度和告警，目前未找到可用的 LSMDEMO 历史入口。还发现部分旧应收按 11 月入账，对应的发运发生在 9–10 月。两项证据均记录在私有任务回执。试点和关账步骤尚未执行。

## P2R2 试点与续跑判据

`p2r2-pilot.py` 无执行参数时刷新线上租户身份、主数据和工艺快照。`--read-chain` 使用私有 ID 台账回读已存在的单据链、财务、库存和追溯。`--execute LSMDEMO-PILOT-20260602` 仅用于当期任务卡授权的 6 月 2 日试点。它还需要 `LSMDEMO_QUALITY_PASSWORD`，通过 `lsmdemo_quality_insp` 的真实身份提交质检。写请求在发送前登记输入指纹，响应和读回确认后才标记完成。待确认的请求须按返回 ID 或业务键查明状态。

试点通过产品接口确认采购收货、领料、六道报工、93 盒成品入库、质检、自提发运及签收。新应收和应付归入 6 月，两张凭证按业务日期生成并过账。两种调料仍在原料仓，现行正式配方的领料单只列主料和包材。自动排产同时产生的一张待开工计划已通过产品接口取消。

末道报工的自动分摊从一张 11 月入库的旧批次扣了 0.814 个包材。新领料批的用量为 92.186 个，余量为 0.814 个。回填后旧批次的用量出现在 6 月，触发逐批库存停止条件。此次 SQL 回填还触发了五张表的更新时间触发器，13 行的 `updated_at` 由数据库自动前移。私有回执保留原值、写后值和相关 ID。6 月账期保持开放。

当前脚本在报工回读后就核对分摊的具体批次。日期事务在提交前核对每行的 `created_at` 和 `updated_at`，后续涉及同类更新时间触发器的修正会回滚。试点状态查明且达到停止条件后，使用只读入口查看回执对应证据。

```bash
python3 p2r2-pilot.py /private/task-directory
python3 p2r2-pilot.py /private/task-directory --read-chain
python3 -m unittest discover -s . -p test_p2r2_dates.py
```

## P2R3 修正试点与按月执行

本轮已复核 6 月 2 日试点的消耗 `5337`。`p2r3-pilot-repair.sql` 默认回滚。它校验快照原值，在同一事务内改归属、同步已用量、报工与分配、直接血缘及投递记录，并移除只由这笔误扣产生的三个派生闭包。`p2r3-pilot-stock-readback.sql` 和 `p2r3-verify-pilot.py` 分别核对逐批库存和完整业务链。试点复核保留两张已过账凭证和四条原分录，按 31 个业务表口径比较其他租户行数。

扩量基于工单批准的租户和窗口。先登录核对账户并取得分批 ID。每笔收货后先回填新批业务日期，再领用实际需求数量，超出需求的采购储备保留在原料仓。生产包材按到期日排序，逐道核对实际来源。出现同材质、同价、同仓的两批分摊时，在扣库前用本批新建的消耗 ID 同步报工分配和血缘，之后由产品结单完成库存扣减。

```bash
python3 p2r3-verify-pilot.py /private/task-directory
python3 p2r3-expand.py /private/task-directory
python3 p2r3-expand.py /private/task-directory --start 2026-06-01 --end 2026-06-30 --limit 1 --execute LSMDEMO-P2R3
python3 p2r3-month-facts.py /private/task-directory 6
```

扩量脚本不带 `--execute` 时只计算日历。带执行参数时一次处理一月。`--finalize-month` 要求该月的完整日历和全部对账证据，然后走产品结账和指定租户的 ETL。每笔链的目录保留单独的创建 ID、写入意向、确认结果、日期前值和财务读回。实际执行、已通过的月份及待续项目以私有任务回执为准。

月份 ETL 用本轮登记的工厂批次和报工主键逐笔核对 Silver 的业务日期，并核对 Gold 的日覆盖。外围设备和班次 SQL 可先在独立的 PostgreSQL 17 临时实例运行 `bash test_p2r3_peripherals_pg.sh` 验证新增 ID、重复执行和其他租户的对照。
