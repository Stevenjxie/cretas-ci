# AI 单入口与 LLM 决策模型案例

现行约束见 [AI 意图与 Tool-Skill 规范](../../.claude/rules/ai-intent-tool-skill-architecture.md)。

## 2026-11-24 上传表问数

- 上传表问数共 16 轮针对原句追加正则。离线回归曾有 574 项通过，测试会直接提供选好的计划或正文，覆盖计算与交付。
- 上线换措辞后，17 个失败评分项对应 15 个不同问句。回放复现 7 句在调用模型前被拒。另 7 句到达计划路径，给校验器题意正确的计划仍被拒。余下 1 句算对了合计，却在正文把行级极值说成日级极值。历史线上模型的原始计划未留档，校验器结论来自可重复的离线回放。
- 决策层给出计划，校验枚举、列值与实体落位，计算与正文、表、图使用同一个结果。用真实模型输出和独立盲测换措辞题覆盖句意；计划桩留给计算和渲染回归。连续两轮未收敛就停止追加规则，先定位出错层。

## Java 短语与早期判型

- 8 月 23 日基线已有 `IntentKnowledgeBase` 短语表，流式也已调用 `detectQuestionType`。11 月 14 日调整早期判型后的流式分支及业务问法护栏，11 月 17 日由 #1790 统一接线。
- 11 月 20–24 日继续新增句式与短语路径，[#2006](https://github.com/cretasfuture-ai/cretas/pull/2006)、[#2012](https://github.com/cretasfuture-ai/cretas/pull/2012)、[#2089](https://github.com/cretasfuture-ai/cretas/pull/2089)、[#2104](https://github.com/cretasfuture-ai/cretas/pull/2104)、[#2130](https://github.com/cretasfuture-ai/cretas/pull/2130)。相关实现包括 `BusinessQueryPhrases`、`NamedReadPhrases`、流式入口和识别管线。
- 确认的错例用于训练语料和独立考题，也可据此修订选项说明与候选意图。人工审核的精确表作为既有能力单独维护，按归一化后的整句相等匹配。不同措辞由决策层判断。

## 2026-11-18 Web 问数据

- 系统聊天曾抢答上传表问题，上传问答没有收到请求。前端按是否选表分流，有表进上传问答，无表进系统聊天。`aiQueryRoute.ts` 还用写操作动词把部分问句送回系统聊天，形成两套问答分支。
- 前端通过同一入口提交问句和选表上下文。由决策层选能力，服务内部按需读取系统或上传表。选表仅限定数据范围，按钮交互、反问和写确认属于同一条链。

## 源码闸与盘点范围

- `scripts/ci/no_sentence_rules_registry.json` 按文件和符号登记已有短语表、句式表和句子裁决正则。Python 用 AST，Java 和前端用语法树提取字面条目。短语映射含意图码，正则按完整表达式和标志比较。条目可删除，等量替换或增加重复项也会失败。日期、单位、数字、区间连接词解析及答复清理均排除在登记范围外。
- CI 比较目标 Git 树的条目与 `scripts/ci/no_sentence_rules_baseline.json` 的上限。提额、删除登记项、改变已登记的提取方式或加例外配置都会失败。确需放行时，由有权限的管理员按仓库规则集绕过必需检查并保留审批记录。
- 登记范围外的启发式扫描只在 PR 作业日志提示人工复核。动态词表、跨文件数据流、非静态拼接和未登记的写法仍须人工审查。新增 AI 入口的登记由 `AUDIT-AI-ENTRIES` 处理。
- `0` 为通过，`1` 为条目或配置违规，`2` 为解析器、Git 或读取目标基线失败。CI 入口为 `Secret regression gate / tracked-secret-scan` 的 `AI sentence rule ratchet` 步骤。

## 每周纠错闭环

线上继续使用普通模型。按 `BASE-TEACHER-STUDENT` 与 `FLYWHEEL-LOOP-DESIGN` 的 11 月 24 日决定，每周用 Claude 或 Codex 套餐额度审计脱敏样本。确认的错例按放行规则纳入训练语料或独立考题，下周复验实际效果。

## 文档盘点

全仓搜索 `PHRASE_MATCH`、`短语`、`关键词意图`，并补查 `关键词匹配`、`短语映射` 和英文 `phrase match`。现行指导更新了根目录 `CLAUDE.md`、`AGENTS.md`、两份路径规则、意图业务域说明、工厂意图目录、意图配置测试流程和 Java 业务流程测试计划。`.codex/rules` 保持指向共用正文。技能里的关键词匹配命中属于测试断言的反模式。历史审计、归档、实施报告、测试结果和客户验收材料保留当时的观察，作为历史记录使用。
