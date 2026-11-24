# AI 能力等级 S1 运维说明

平台目录初始化三档 draft。工厂分配由平台逐厂授权。Python 和 Java 各自每 15 秒读取一次分配名单，名单最多 10,000 家。首次读取失败时为空，后续失败保留上一份成功值。启用或撤销分配后，验证两端快照均已刷新。启用 Java 意图等级前还应确认两端连接同一 SmartBI 库，并覆盖现有 Python matcher 的启用范围。

两端每次成功刷新都记录最后成功时间和名单大小。超过 60 秒未成功时告警一次，直到刷新恢复。启动后始终失败时从进程启动计时，日志中的最后成功时间为空。

已分配工厂的配置失效时回落旧模型链和旧缓存键，并返回 config_unavailable。保密读取沿用工厂现有策略。尚未接等级路由的 AI 入口继续走原有模型链，对已分配工厂使用 basic/legacy 缓存分区或跳过缓存。

已分配档位的保密厂在 Python 意图识别原话模式下继续沿用 Steve 2026-10-29 裁定的例外。用户原话中的工艺保密品名随原话发送给识别模型。见 [工艺保密品名 AI 外发规范](../security/process-secret-ai-egress.md)及 common/llm_client.py 的 _names_for_this_request。

## 请求与计量

首轮由服务端生成回合 ID。Python 通过 X-AI-Turn-Id 响应头和流式 ai_turn 事件返回带签名的重试凭据。Java 转发已分配工厂的提示头和凭据。客户端可在同工厂、同用户、同场景重试时传回该头。未带有效凭据的重试视为新回合。

smart_bi_llm_usage 追加真实供应商尝试和业务结果记录。重复写入同一尝试 ID 幂等。smart_bi_ai_level_turns 按工厂、场景、回合、实际档和链版本聚合。切档重试保留各档读数。新用量只影子记录。分级语料附加字段需显式训练授权，既有匿名采集规则继续适用。

普通与流式响应共用业务失败判定。计量后台将 success=false、incomplete=true、非空 incompleteReason、SSE error、未完成断连和空回答计为失败。用量管理查询排除 __turn__ 和 __request__ 影子行。SQL NOT IN 也会排除 NULL，正式用量表以 provider NOT NULL 禁止写入这种行。

## 入口与缓存

入口登记表位于 smartbi/services/ai_level_routes.py。运行时使用 FastAPI 匹配的路由模板，包括动态参数。已分配工厂请求即使漏登记也会使用共享缓存的 basic/legacy 分区，无法分区的旧叙述或物化缓存直接跳过。Python Gate 从挂载的路由追踪模块和函数调用，检查能抵达模型或分析缓存出口的入口是否登记。

| 缓存点 | 等级处理 |
| --- | --- |
| Java 意图 LRU | 分配快照控制是否绕过旧 LRU。配置失效可查旧键。 |
| 上传普通、流式、限制金额、行级计划及程序聚合 | Redis 统一结果键分区，分级路径跳过旧物化答复。 |
| 上传进程级行计划、会话摘要 | 模型计划键及摘要键分区。已鉴权上传沿用旧 PG 回答的访问限制。 |
| 图下洞察、财务图表 analyze、工厂图表规划及排序 | Redis 结果键含实际档与链版本，分级图下回放跳过旧语料缓存。 |
| 综合、生产综合及自定义洞察 | Redis 结果键分区，分级综合跳过旧精确及语义叙述缓存。 |
| 动态物化分析、重分类、Gold 分析结果 | 共享生成 Redis 键按档分区。旧物化表无法分档，按档请求跳过旧结果读写。已分配厂的脱离请求物化任务也跳过旧表写入。 |
| Chat drill-down、benchmark、root-cause、multi-dimension | 旧进程缓存与流式 Redis 键进入基线分区。 |
| AI Proxy、图表推荐、结构检测、字段映射 | 应用结果缓存、推荐缓存及共享 LLM 缓存使用等级分区。 |
| 手册问答 | 已分配工厂跳过共享问答 LRU。 |

## 迁移与回滚

发布入口 scripts/deploy/deploy-smartbi-python.sh 正常部署调用 apply-smartbi-migrations.sh，默认不传 --target。只有显式传 --migration-target 才下发 --target。S1 使用 V20261125_02，排在已入主线的 V20261125_01 之后。原 V20261124_01 文件号只用于本地预审，正式发布只使用新文件号。

SmartBI runner 每个版本使用一个事务。S1 将锁等待上限设为 2 秒，单条 SQL 上限设为 15 秒。用量索引只索引存在相应 UUID 的行。大表预检若发现索引扫描超过预算，由数据库 owner 在维护窗口用同定义的 CREATE INDEX CONCURRENTLY 在事务外预建，并在运行正式迁移前核对 pg_index.indisvalid。失败的无效索引须先走数据库维护流程。

运行时回退先撤销工厂分配并验证快照。若需撤回数据库入口，先回滚 Java/Python 制品，再由数据库 owner 执行 backend/python/smartbi/database/rollback/AI-LEVELS-S1.sql。脚本保留既有用量和已记录的影子明细，移除等级视图、名单函数及配置授权。回滚后验证旧十列写入及历史用量读回。迁移跟踪记录保留，重新启用走已审核的前向修复或由 owner 复核后重放原迁移。
