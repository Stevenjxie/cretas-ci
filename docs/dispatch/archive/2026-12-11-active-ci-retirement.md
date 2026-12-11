# 旧 Windows CI 调度归档

`4f9979aadf` 将公开仓库工作流切回 GitHub 托管 runner。现行 [CI runner 路由](../../../.claude/rules/ci-runner-routing.md) 登记了 canada-mini 等例外，并记录 Windows 自建槽已退役。下面两条从在飞索引移到这里，供后续排查追溯。

- `CI-SIX-WORKFLOWS-STILL-PINNED-TO-HOSTED-20260907` 原计划把部分托管作业迁到 `windows-wsl-ci`。#758 曾验证 Java、Web 和扫描作业运行，后续定时及 Docker 作业迁移继续等旧槽。现行路由已取代该迁移计划。见 [9 月 CI 恢复记录](2026-09-09-ci-recovery.md)。
- `CI-WEB-ADMIN-VITEST-IS-FLAKY-ON-SELF-HOSTED-20260909` 记录同一提交在 Windows 自建 runner 跑两次，各失败 3 个文件、4 个测试，失败文件无重叠。Windows 槽退役结束了这条旧环境复测。现行 Web runner 的稳定性仍以对应环境的实际运行结果为准。见 [原任务证据](2026-09-07-new-tickets-detail.md)。
