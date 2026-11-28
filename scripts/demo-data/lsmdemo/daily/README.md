# LSMDEMO 每日数据

Aurora 于上海时间 23:00 读取 LSMDEMO 在用主数据与前七天摘要。Ollama 允许使用本机 `qwen3.5:27b` 和 `qwen3:14b`，优先使用前者。模型返回的 JSON 经 Schema 和业务校验后才进入执行器。最多三次尝试，并记录每次推理与校验的耗时。模型输出只选择主数据和业务数量，API 路由、权限、审批、库存和会计规则由执行器固定。

沿用 #2319 验收过的六工序、25 kg 投料、250 g/盒链。日计划的出成率是成品净重除以投料重。结算同时记录抽样不合格盒数和合格盒占比。终检只放行合格的成品批。采购覆盖单批需求的 105–120%。领料核对采购收货批号。包装报工按产品 FEFO 分配，允许消耗旧包材。用计划 ID 和报工产出批次 ID 读回实际消耗，逐一核对来源批的实扣量与剩余量。设备告警 API 仅在 LSMDEMO 无启用推送的注册设备时使用。Windows 读数通道是只读的，本运行模式的事件候选只提供设备告警。

每天持久化一份计划和单据检查点，业务键为 `LSM-YYYYMMDD-NN`。正常重跑沿用计划和已确认单据。订单提交响应中断时按同一业务键、操作人、日期、单头和明细精确回读。其他结果不明的步骤保留原检查点，按对应 API 和业务 ID 对账后处理。前一营业日存在业务检查点且缺少当日完成证据时，后续日跑退出 1。已有历史主线订单的日期退出 2。`--date` 用于显式指定验收日期，等该日期实际到来后再运行，以便 AR、凭证和 ETL 都使用服务器当天日期。当期须已开放，午夜前保留四分钟给已发出的请求完成。

## 运行时文件

任务目录为 `~/.local/share/cretas-lsmdemo-daily`，权限 `0700`。以下文件由运行账号持有且权限为 `0600`。

- `credentials.env` 包含 `LSMDEMO_PREFLIGHT_PASSWORD` 和 `LSMDEMO_QUALITY_PASSWORD`，每行 `NAME=value`。读取时保留等号后原值。
- `master-sample.json` 使用 P2 回执目录内确认的 LSMDEMO 主数据模板。每次运行重新核对 SKU、工艺版本、仓库和物料，供应商从覆盖全部 BOM 的在用演示供应商中选择。

在两台机器部署同一份日跑源码和 #2319 执行器，Aurora 还要求同一检出树中的 `scripts/ops/aurora_chart_gateway.py`。用 Aurora 运行账号的 Python 虚拟环境安装 `requirements.txt`。推理期间检查 F006 套接字和内存压力，F006 开始工作时退出本次推理。

Windows 定时任务于上海时间 22:55 通过现有 `aurora-mini-pomelox` SSH 启动任务专用本地套接字，再通过现有 `aliyun-new` SSH 响应固定 SQL 的只读请求。对照工厂计数和数据库专属对账通过此通道，SmartBI 状态通过产品 API 读取，ETL 后精确事实行由 Windows 查询。Windows 服务命令如下，路径指向 Aurora 中的实际源码与虚拟环境。

```text
python relay.py serve --source <Aurora的daily目录> --python <Aurora的venv/bin/python> --seconds 3600
```

日跑前用相同 Windows 账号建立读数通道。当前任务使用交互账户登录运行。

写入开始后中继中断时，先恢复中继，再在同一上海业务日使用已存计划和检查点重跑。跨日后，运行器保留业务单据及待确认检查点，并拦截后续日跑。届时按检查点的订单键和返回 ID 只读核对报工来源批、结算、发运、AR、凭证与 SmartBI 事实。未收齐同日证据的链路保持待核对状态。

```bash
python scripts/demo-data/lsmdemo/daily/run.py preflight
python scripts/demo-data/lsmdemo/daily/run.py execute
python scripts/demo-data/lsmdemo/daily/run.py probe --probe-model-port 1
```

在 `America/Los_Angeles` 的 Aurora 上，用同一个 Python 虚拟环境运行 `schedule.py --output <plist-path>`。发布时用 `plutil -lint` 检查该文件，再加载为当前用户图形会话下的 `com.cretas.lsmdemo-daily`。当地冬令时 07:00、夏令时 08:00 对应上海 23:00。plist 注册两个候选小时，进程按上海时间确认当天触发。首个允许执行的上海业务日为 2026-11-28。`schedule.py` 输出下一次业务触发的两地时间。以 `launchctl list com.cretas.lsmdemo-daily` 读回加载状态。

## 验证结果与退出码

每次进入日跑或手工诊断，`ledger.jsonl` 追加一行。完整 `status-<run_id>.json` 记录模块前后行数、源批 ID、库存、AR/AP、SmartBI 作业受理编号和批次事实行读数。SmartBI 完成判据使用租户状态推进及本次批次 ID 的事实行。

Windows 定时运行 `python alerts.py --output <本地状态文件绝对路径>`，通过同一 SSH 路径拉取 Aurora 的 ledger、最近状态和对应真实日跑的完整对账证据。缺少当天应有样本、读取失败或运行 ID 对不上时返回 2，并更新本地状态。将 Aurora 的 `probe` 指向未监听的本机端口会返回 2，可在两端按同一运行 ID 核对告警。

- `0` 日跑完成并读回正数的当天精确批次事实，或已完成所请求的只读预检。
- `1` 数据校验、对账、隔离或链路异常。三家对照租户只要有计数变化便停止，即使变化来自另外一个运行任务。
- `2` 当次没有足够可信的样本。典型情况包括模型不可达、身份校验失败、日期还没到和历史主线已造数。

```bash
python -m unittest discover -s scripts/demo-data/lsmdemo/daily -p 'test*.py' -v
bash scripts/demo-data/lsmdemo/daily/test-events.sh
```
