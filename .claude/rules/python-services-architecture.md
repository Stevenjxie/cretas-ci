---
paths:
  - "backend/python/**"
---

# Python 服务架构规范

**最后更新**: 2026-11-25

## 核心原则

**所有 Python 服务统一部署在一个进程中**（`backend/python/main.py`，端口 8083），模块化组织代码，禁止端口和进程泛滥。

AI 对话共用一个入口，由 LLM 决策模型（决策层）理解句意。下表记录内部服务前缀。新增模块时遵守 [AI 意图与 Tool-Skill 规范](ai-intent-tool-skill-architecture.md)，已有句式分流只减不增。

## 路由规范

| 模块 | 路由前缀 |
|------|----------|
| SmartBI（Excel/图表/预测） | `/api/smartbi/*` |
| Statistical | `/api/statistical/*` |
| Chat（AI 对话/drill-down） | `/api/chat/*` |
| Insight | `/api/insight/*` |
| Intent Classifier（ONNX） | `/api/classifier/*` |
| Food KB（RAG + pgvector） | `/api/food-kb/*` |
| Efficiency（人效识别） | `/api/efficiency/*` |

## 添加新模块

1. 建 `new_module/{api,services}/` 目录
2. `main.py` 注册路由：`app.include_router(new_module_api.router, prefix="/api/new-module", tags=["NewModule"])`
3. 如 Java 需调用：`PythonSmartBIConfig.java` 加端点 + `PythonSmartBIClient.java` 加方法

## 阿里云模型（Steve 2026-11-25）

- 不用 `qwen3.8-flash` 做任何事：线上各槽、看图、评测、批量、回放、蒸馏老师都算，任何账号都不行。
- 阿里云只用 A、C 账号还有免费额度的模型。额度以百炼控制台当天的免费额度页为准，「免费额度用完即停」要开着；探针返回 200 不等于免费（额度用完可能在计费）。
- 新增或恢复 (账号, 模型) 要有当天控制台截图或 Steve 确认，写进 `llm_router` 的复审记录。
- 会打到线上意图链的批量评测也算使用，跑之前先看链上是哪个型号。
- 线上替换由一个 PR 统一做（登记 B467）；替换上线前，线上粗选和看图还在用它，不许再新增调用。

## 禁止事项

- 不要创建新的独立 Python 服务（新端口/新进程）— 只用 8083
- 不要在模块外放业务代码
- 不要硬编码 URL / 数据库密码（用配置文件 / `.env`）

## 部署

`./scripts/deploy/deploy-smartbi-python.sh`；服务器目录 `/www/wwwroot/cretas/code/backend/python/`（venv38，restart.sh 管理）。端口分配：8083 Python 统一 / 9090 embedding gRPC / 10010 Java。
