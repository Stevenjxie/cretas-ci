# Claude 输出不进训练（HARD RULE，Steve 2026-12-10）

Anthropic 条款不许用 Claude 输出训练竞争模型。⛔ 任何 Claude（任何型号、API/会话/子代理）不得生成、标注、裁决、打分、纠错会进入训练/蒸馏/校准/阈值的数据，不当评测金标，不当老师；Claude 会话原始记录不读不导出。抽检只报可疑交非 Claude 复核。产品内 Claude 答用户可以，训练导出由 `teacher_provenance` 挡。

闸：`backend/python/tests/test_no_claude_output_in_training.py`；`distill_common.forbid_anthropic` / `has_anthropic_label`。拿不准按是处理。细节 `docs/rules-casebook/no-claude-output-in-training-details.md`。
