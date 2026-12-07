---
paths:
  - "backend/java/**"
  - "backend/python/**"
  - "web-admin/src/**"
  - "frontend/CretasFoodTrace/src/**"
---

# AI 意图识别 & Tool-Skill 架构规范

**最后更新**: 2026-12-07
**方向批准**: Steve 12-07 批准方向（ARCH-LLM-TOOLS-P2-1207）

## 架构与硬约束

- 用户只有一个 AI 入口，Python 和 Java 是内部分工；入口内只有一个共享切换点，`/execute` 和 stream 均在此切换，不能各自漂移。新读路径是入口内的模式，禁止另开与入口并行的聊天路由、前端按句子分流或恢复 SQL 模式。
- 日常只读问答逐步转向「大模型选工具、填参数；Java 在确定性护栏后执行」。仅对 READ 白名单工具生效，按工厂 × 入口配置开关，默认关闭；该范围内替代「目的 → 意图 → 工具」链，不删除旧管线，按配置切回。
- 护栏包括：从已认证上下文取得身份、租户隔离、权限码 ENFORCE、schema 与参数校验、条件完整性及失败即关、事实与数字有据。权限拒绝不得通过回退绕过；不可用时如实说明，禁止假数据和静默降级。
- 写操作、写确认、任务续办本阶段继续走旧链。新路径只能返回结构化「交旧写链处理」动作，不携带写权限或可执行的确认；不得改变已有待确认任务。
- 禁止用句子、关键词、正则、句式或短语包含预先拦截、改写或改判模型对句意的理解，也禁止按词选工具。`IntentKnowledgeBase`、`BusinessQueryPhrases`、`NamedReadPhrases`、`detectQuestionType`、`conversation.py`、`row_level_qa.py`、`upload_daily_ask.py` 等存量只减不增。
- 旧链保留人工审核的归一化整句精确表、按钮快通道，以及实体候选、枚举与条件校验、权限、写确认和否定拦截；不得新增句子规则。候选可重叠，语义选择由模型完成，所有执行均受护栏约束。
- 业务能力只用 Tool / Skill，禁止创建或恢复 `IntentHandler`、`AbstractSemanticsHandler`、`service/handler/` 及 handler 路由。
- ⛔ 永不用 `qwen3.8-flash`；阿里云 B decision model 已付费、可用（Steve 12-06）；其余阿里云型号只用白名单内当天有免费额度的，或使用本地 27B。评测金标由 astra / Fable 评判，标注来源、`train_corpus=false`，只进评测集，不进训练语料。
- 同一模块两轮未收敛就停，先查根因；离线题目、手写计划桩、规则不得出自同一人，验收须有真实模型输出和别人出的盲测换措辞题。例外须经 Steve 明确批准，由有权限的管理员按仓库规则集绕过必需检查并留下审批记录；见 [决策层案例](../../docs/rules-casebook/ai-decision-core-cases.md)。

## 新读路径：工具与候选

- 每个工具须声明非空且明确的权限语义，完成只读和副作用审计；未完成的工具执行入口不可达。服务端按认证主体和工厂、权限码及 READ 白名单过滤模型可见工具，并在执行时再次强制校验。
- 区分条件未指定、已解析、已说明但未解析；已说明而未解析须追问或明确查不到，绝不丢条件扩大为无过滤查询。名称、编号、日期、范围、状态、单位、仓库、供应商及否定条件均须覆盖。
- 首批模型只选工具、填参数，不读取工具结果、不编写数字；Java 渲染回复，事实与数字须有来源。参数须经过 `LlmParameterGrounding` 同一套规则，禁止旧链再次抽参或改写。
- 候选顺序：权限码 + READ 白名单 → 语义检索 8–12 个 → 加入常驻 KB、追问、交旧写链，总数 ≤16；找不到时最多扩大一次至 ≤24 再选，仍不确定则追问。记录候选并独立测召回，不用词到工具的路由。
- 审计记录参数及候选摘要、提示词 / schema 版本、实际 provider / model 和任务状态指纹；配置或审计失败须安全终止。

## 分阶段门槛

- P0：先修 B616、KB-NONE，完成只读工具条件失败即关、权限声明及 F006 ENFORCE、按权限码过滤和审计契约。
- P1：冻结独立评测集，在授权环境以真实模型验证首批工具、参数、权限、条件、事实、延迟及回退；P2：F006 影子配对，不改变活动任务或写确认。
- P3：F006 按工厂 × 入口分档灰度，各档满足门槛才继续；P4：逐工具、逐厂扩大，每次只扩一个维度。每阶段读数交 organizer，汇报 Steve 后进入下一阶段。
- 数量、时长和共同质量、召回、延迟、不退步及回退门槛以任务卡 `ARCH-LLM-TOOLS-P2-1207` 和 `ARCH-LLM-TOOLS-P2-EVAL-1207-astra` 第 5 节为准；门槛是放行条件，不是已完成的成绩。
- 零容忍：权限违规、跨租户、未确认写、禁用模型调用、丢条件扩大查询、无依据数字；任一出现立即停止该范围并切回。白名单外的计费调用同样零容忍并立即切回。

## 添加 Tool 与 Skill

- 新 Tool 在 `ai/tool/impl/{domain}/` 继承 `AbstractBusinessTool`，实现 `getToolName()`（`{domain}_{action}`）、`getDescription()`、`getParametersSchema()`、`getRequiredParameters()`、`doExecute()`；确认 `@Component` 注册进 `ToolRegistry`。
- 旧链需要意图时，在数据库 `ai_intent_config.tool_name` 绑定 Tool；新读路径按白名单与权限声明接入，不以意图绑定作为前置。支持预览的 WRITE Tool 覆盖 `supportsPreview()` 和 `doPreview()`，预览不实际修改。
- Tool 注入 `AIIntentService` / `AIEnterpriseService` 须用 `@Autowired @Lazy` 打破循环依赖；不同包同名 Tool 须改类名或显式指定不同的 `@Component` 名称，避免 Bean 冲突。
- Skill 编排多个 Tool，复杂查询需调用 2+ Tool 时使用；注册优先级：数据库 SmartBiSkill > SKILL.md 文件 > 内置 Skill。

## 关键文件

`ai/tool/AbstractBusinessTool.java`、`ai/tool/ToolRegistry.java`、`service/impl/IntentExecutorServiceImpl.java`、`service/skill/impl/SkillRegistryImpl.java` / `SkillExecutorImpl.java`、`service/ToolRouterService.java`、`entity/config/AIIntentConfig.java`。
