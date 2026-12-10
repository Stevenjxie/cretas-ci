# Claude 输出不进训练（HARD RULE）

**最后更新**: 2026-12-10（Steve 定；此前两个 Claude 账号先后被 flag / 停用）

Anthropic 条款不允许用 Claude 的输出训练与之竞争的模型。本项目自有模型（意图学生、决策模型、重排器、任何微调/蒸馏/LoRA）的数据链里，⛔ 不得出现任何 Claude 产出。

## ⛔ 禁止（Claude Code 会话、子代理、Codex 派出的脚本一律适用）

1. 用 Claude（任何 `claude-*`、Fable、Opus、Sonnet、Haiku，经 API、Claude Code 会话、子代理）**生成**训练/蒸馏样本或改写说法。
2. 用 Claude **标注**、**裁决**（2-of-3 / 多数票）、**打分**、**纠错**会进入训练、蒸馏、校准、阈值选择的数据。
3. 把 Claude 的判断当**评测金标**再拿去选模型/调阈值/回流语料；评测判定改用非 Anthropic 模型或人工。
4. 让 Claude 当「老师」参加老师对比（bakeoff）、委员会投票。
5. 把 Claude 会话/子代理的原始记录（jsonl、`tasks/*.output`）读进上下文或导出成语料。

## 允许

- 产品里 Claude 回答用户（`common/llm_anthropic.py`）；这些回答进飞轮表时由 `teacher_provenance` 导出闸挡在训练导出之外。
- Claude 写代码、审代码、做运维、写文档、做与训练数据无关的分析。
- Claude 抽检训练数据时只能报告「这条可疑」由非 Claude 流程复核，⛔ 结论本身不当标签、不进语料。

## 代码闸

- `backend/python/tests/test_no_claude_output_in_training.py`：仓库不得 `import anthropic`；训练/标注目录（`scripts/finetune`、`backend/python/blacklake`、`backend/python/scripts`）不得指向 `api.anthropic.com`。
- `scripts/finetune/distill_common.py`：`forbid_anthropic(model)` 拦生成/标注/裁决模型；`has_anthropic_label(row)` 拦带 Claude 标签的样本；`ctx_student` 训练入口遇到即拒收。
- 已删：`scripts/finetune/distill_claude_teacher.py`、`backend/python/blacklake/teacher_eval.py`。Anthropic 评测密钥已停用。
- 仓外 Claude 产出的数据与由其训练的 student-v1/v2 已隔离在 `Documents/Cretas意图蒸馏-20261111/_QUARANTINE-claude-output-20261210/`，⛔ 不得再用于训练或上线。

新老师、新标注流程上线前先过上面这几道闸；拿不准某个模型是不是 Anthropic 的，按是处理。
