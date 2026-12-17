"""
Multi-provider LLM router with per-account allowlisting and fallback.

With Aliyun off, each worker admits one 27B INSIGHTS stream per node.
Aurora also counts streams against its shared cap. With Aliyun on, the
INSIGHTS client's semaphore wait times out after 30s with LocalModelBusy.

Per-slot DEEP fallback chains (rebuilt 2026-05-31, Steve directive): each SLOT
has a list of (account, model) entries. The router tries them in order; an
exhausted free model returns 403 FreeTierOnly and falls to the NEXT entry.
Some entries have owner-approved pay-as-you-go billing.

🔴 2026-11-25 Steve 定(B467): qwen3.8-flash 什么都不用它做; 阿里云只用 A、C 两个账号还有免费额度的模型。
模型与到期日见 `_SAFE_MODELS`。额度用完就 403, 链自动换下一跳; 到期日当天起硬拒。
链 = 阿里云 A、C + 本地 local_canada/qwen3:8b; 实测本地胜任的槽(`_LOCAL_FIRST_SLOTS`: chat / simple_text /
chart / mapper)本地第一, 其余阿里云第一、本地兜底。本地一跳有并发上限(`_LOCAL_MAX_INFLIGHT`), 忙时直接换阿里云不排队。
工厂问数显式选用本地规划通道，前台使用 Rex，后台使用独立 Aurora 网关。
OpenAI / Anthropic 的提供方代码在(Anthropic 走原生 Messages API, `common.llm_anthropic`), 但**默认不进任何链**:
只在配了出口 `LLM_EGRESS_PROXY` + key 时可选启用(意图细选 Luna = `call_decision_choice`;
生成链另需 `LLM_PAID_GENERATIVE=1`, 追加在阿里云与本地之后)。

⚠️ 2026-10-07: `aistore` / `deepseek` / `zhipu` 三类账号已整体清出(Steve 复审裁定
「清掉死通道, 大模型后备只留我们自己的阿里云账号」, 见 `_REGISTRY_AUDIT_DATE` 上方)。
2026-11-25 起在册的云账号是 aliyun_a_vl / aliyun_c_vl(B 账号停用), 加自有机器上的 local_canada 和
aurora_chart。下面 09-15 那段是当时的订正, 存档。

⚠️ 2026-09-15 订正: 上面原文写的是「≥10 个模型横跨 aliyun_c → aliyun_b →
aliyun_a → zhipu」。那条链**早就不存在了** —— `_provider_config` 里的通用文本
账号只剩 `aistore` / `deepseek` / `zhipu`, aliyun 三个通用账号已整体退场。
注释与实现漂开的期间, 任何照它推理的人都会得到一个自洽但错误的结论
(本次就是: 先按注释以为 VL 只是「链里的候选都 403」, 实测才发现是**空链**)。
⇒ 只保留今天仍然成立的那部分。⚠️ 同一句过期描述在本文件里还有两处
(`Chain — 5 providers` / `Chain order — providers`), 其中 `_provider_config`
上方那处随本次改动一并订正; 另一处已登记, 本次不动(brief 限定 scope)。

No client-side quota estimation. Free-tier candidates rely on their account's
免费额度用完即停 setting (Steve 2026-11-25 口头确认 A、C 两个账号都开着);
owner-approved paid candidates can incur usage charges.
Circuit breakers are keyed per (account, model).

The metrics hook in common/llm_metrics.py records each attempt (including
failed fallback attempts) so we have per-account usage visibility.

Usage:
    from common.llm_router import call_chain, SLOT
    with llm_caller_context("chart", factory_id="F001"):
        resp_json = await call_chain(SLOT.CHART, payload)

    # Streaming variant (Apr 25 2026, E2a):
    from common.llm_router import call_chain_stream, SLOT
    with llm_caller_context("chat"):
        async for event in call_chain_stream(SLOT.CHAT, payload):
            if event["type"] == "delta":
                print(event["text"], end="")
            elif event["type"] == "usage":
                total = event["tokens"]
"""
from __future__ import annotations

import asyncio
import json
import datetime
import logging
import os
import tempfile
import time
from contextlib import AsyncExitStack
from contextvars import ContextVar
from enum import Enum
from pathlib import Path
from threading import Lock, RLock
from typing import Any, AsyncIterator, Awaitable, Callable, Dict, List, Optional, Tuple, Union
from urllib.parse import urlsplit
from urllib.request import getproxies

import httpx
from collections.abc import MutableMapping
from aliyun_switch import aliyun_enabled, decision_cloud_enabled, glm_choice_enabled

from common.llm_client import (
    EgressRedactionError,
    _egress_all_factories,
    _egress_factory,
    current_egress_tokens,
    get_decision_http_client,
    routed_send,
    get_llm_http_client,
    get_llm_proxied_http_client,
    egress_proxy_url,
    prefetch_names_for_request,
    reset_prefetched_names,
)
from common.llm_decision_guard import DecisionsGuard, DECISIONS_POOL_WAIT_SECONDS, record_decision_outcome
from common.llm_egress_text import StreamRestorer
from common.llm_anthropic import UntranslatableRequest as _UntranslatableRequest
from common.llm_anthropic import stream_event as _anthropic_stream_event
from common.llm_anthropic import to_messages_request as _anthropic_request
# ⛔ 模块级 import: 放在函数里的话, import 失败会被那个 `except Exception:
#    logger.debug(...)` 吞掉 —— 记账**静默停摆**而没有任何信号。
#    llm_budget 不 import llm_router, 无循环依赖。
from common.ai_failures import MESSAGES, failure_text
from common.llm_budget import record_local

logger = logging.getLogger(__name__)


# ─── Runtime PAID-model denylist guard (2026-06-11 key rotation incident) ───
# Belt-and-suspenders: even if config drift sneaks a PAID (off-free-allowlist)
# model back into a chain, the per-attempt call path REFUSES to call it and
# skips to the next chain entry. These exact codes caused the 2026-06-11 bill
# (keys rotated to new accounts → stale allowlists → these off-list models
# silently billed when free heads exhausted). Aliyun's 免费额度用完即停 toggle
# ONLY protects models ON each account's free allowlist; an off-list model has
# no toggle and bills silently.
_PAID_MODEL_DENYLIST: frozenset = frozenset({
    "qwen3-max",              # bare — not on any rotated account's free list
    "qwen3-max-2026-01-23",   # off-list on rotated accounts
    "qwen-max",               # bare — not free
    "qwen-plus",              # bare — use qwen-plus-latest (free) instead
    "qwen3.5-122b-a10b",      # not on allowlist
    "qwen3.8-flash",          # 2026-11-25 Steve 定: 不用它做任何事
    "qwen3.7-flash",          # 2026-11-25 同上
})

# 2026-11-18 Steve 裁定: qwen-max 系列整体禁用(不止裸名, 带日期/-latest/-preview 的也禁)。
# 只按前缀禁 qwen3-max / qwen-max, 不禁 qwen3.7-max-2026-06-08 —— 那是当前免费的质量主力型号。
# 2026-11-25 Steve 定(B467): qwen3.8-flash 不做任何事, qwen3.7-flash 一起停。按前缀禁, 带日期或后缀的同样拒,
# 任何账号、任何环境变量覆盖都一样。
_PAID_MODEL_PREFIX_DENYLIST: tuple = ("qwen3-max", "qwen-max", "qwen3.8-flash", "qwen3.7-flash")


def is_paid_denied(model: str) -> bool:
    """单一判定入口: 精确名单 ∪ 禁用前缀。call_chain / call_chain_stream 与直连判定都用它。"""
    m = (model or "").strip().lower().rsplit("/", 1)[-1]  # 「供应商/型号」写法也认得
    return m in _PAID_MODEL_DENYLIST or m.startswith(_PAID_MODEL_PREFIX_DENYLIST)


# 2026-11-18 Steve 裁定: 不用 Qwen 向量模型(text-embedding-* / qwen*-embedding)。
# 生产 embedding 只用本地 gte-base-zh(Java embedding-service, gRPC)。
def is_banned_embedding_model(model: str) -> bool:
    m = (model or "").strip().lower()
    return "embedding" in m and ("text-embedding" in m or "qwen" in m)

# ═══════════════════════════════════════════════════════════════════════════
# Billing-safe model registry (per-(account, model)) — 2026-07-01 rebuild.
# Console scrape 2026-06-30/07-01 (aliyun a/b/c), live-probe verified (~40 pairs,
# 0 mismatch, account identity confirmed). 6-agent audit hardened. Spec:
# docs/superpowers/specs/2026-07-01-smart-llm-router-spec.md
#
# ⛔ BILLING INVARIANT: _SAFE_MODELS contains only account/model pairs backed by
# verified free-quota auto-stop OR explicit owner authorization for paid use.
# Warehouse-only pairs additionally require explicit runtime switches.
# The router refuses every unlisted pair; it cannot identify a paid 200 response.
#
# ⛔ For free-grant entries: ON-toggle = SAFETY; expiry date =
# ORDERING/availability ONLY. Paid entries need explicit owner authorization.
#
# ⛔ PER-(account, model): the SAME model has DIFFERENT toggle state per account —
# deepseek-v4-pro is ON on aliyun_c but 不支持开启(PAID) on aliyun_b. A global
# model allow/deny is WRONG.
#
# 2026-08-09: kimi-k2.7-code / qwen3.5-ocr were previously logged here as
# "未开启(BILLS) on b" (per a 2026-06-30 scrape) and excluded from aliyun_b. The
# 08-09 audit found the opposite: aliyun_b's 「免费额度用完即停」toggle is ON
# for both. Evidence: aliyun_b's own console screenshot that day lists both with
# ~1,000,000 remaining free quota, expiring 09-14; and aliyun_b returned 403
# AllocationQuota.FreeTierOnly for several OTHER models that same day, which is
# only possible when that account's 用完即停 setting is already ON — so a 200
# from aliyun_b is free-quota-served, not billed. Both are now registered below.
#
# Value = free-grant expiry date (own date from console; account bulk-expiry for
# exhausted-ON models that showed no date; None for tencent/zhipu which have no
# DashScope expiry — they are billing-safe via their own 用完即停/pool cap).
# ═══════════════════════════════════════════════════════════════════════════
# ── 2026-09-16 复审 (registry 自 09-04 超龄, test_registry_audit_date_is_not_stale 红) ──
# 证据: prod 上 `python -m scripts.probe_llm_registry`(经 _apply_slot_params, 判非空 content),
#   09-16 共探 10 条:
#   · aliyun_c/a/b_vl qwen3.8-flash + aliyun_a_vl qwen3.7-flash  ✅ 有内容; 「用完即停」
#     证据同 09-15 #793/#816(403 FreeTierOnly 而非计费 200) —— 判据两边都有。
#   · deepseek ×2  401 key 无效(至少自 09-10)   → owner 09-16 裁定「暂时不用管」, 原样保留;
#     调用时它们本来就 401 → 下一跳, 不计费。换 key 后重新跑探针再登记。
#   · zhipu glm-4.5-air  429 配额用尽              → owner 09-16 裁定「暂时不用管」, 原样保留。
#   · aistore ×3  09-13 已过期(401)                → `_refuse_reason` 到期日起硬拒, 惰性条目;
#     ⚠️ 故意不在本轮清理: 它们还钉在 _MINIMAL_SAFE_SET / 延迟表 / 四个槽池 /
#     test_llm_router_aistore.py 里, 清理是一次注册表重构, 另立任务。
# ⇒ 注册表内容**不变**, 冻结表不变, 只推审计日期。
# ⚠️ 推日期不改变 prod 行为: _MINIMAL_SAFE_SET 现在等于整张注册表(10/10), stale 与否
#   _refuse_reason 对 10 条的结果逐条相同(09-16 用两个日期各算一遍实测, 见 PR 描述)。
# ⚠️ 每日探针 cron 在 47 上最后一次跑是 09-10, 之后没日志 —— 与本仓 cron 告警无人读同源。
#
# ── 2026-10-07 复审 (Steve 裁定「清掉死通道, 大模型后备只留我们自己的阿里云账号」) ──
# 证据: prod 47 上 `python -m scripts.probe_llm_registry` 同一套 `_run()`(经 normalize →
#   _apply_slot_params, 判非空 content), 从 8083 进程 environ 只导 LLM_* 前缀;
#   2026-10-07 10:27 CST 共探 14 条, ok 4 / 非 ok 10。逐条读数见下面 `_REGISTRY_AUDIT_PROBE`。
# 删 6 条(三类账号整体出局, 连同 _MINIMAL_SAFE_SET / _CAPABILITY / _PLAN_SCHEMA_VIOLATIONS /
#   _TEXT_TAIL / _QUALITY_TIER_POOL / _SLOT_POOLS / _ABSOLUTE_LAST / _provider_config /
#   DEFAULT_CHAIN 里按这三类账号键的条目):
#   · aistore DeepSeek-V4-Flash-A / Qwen3-235B-A22B / Qwen3-32B   401, 09-13 已过期
#   · deepseek deepseek-v4-flash / deepseek-v4-pro                  401 key 无效(至少自 09-10)
#   · zhipu glm-4.5-air                                             429 配额用尽
# 留 8 条(aliyun 三个逻辑账号的全部现存条目, 一条未加):
#   · 活: aliyun_c_vl / aliyun_a_vl qwen3.8-flash、aliyun_a_vl qwen3.7-flash、
#         aliyun_a_vl deepseek-v4.1-flash(仓库专用, 仍需 LLM_WAREHOUSE_V41_ENABLED=1)
#   · 🔴 当天 403 quota 的 4 条**原样保留, 报 owner 裁定**(brief: aliyun 条目死了只报告,
#     ⛔ 不自作主张删/留): aliyun_b_vl qwen3.8-flash(文本地板与 VL 链的第三跳)、
#     aliyun_a_vl kimi-k3 / qwen3.8-27b / qwen3.8-max-0902(仓库识图候选)。
#     403 FreeTierOnly = 「用完即停」生效, 不计费; 链上表现是一跳 403 → 下一跳。
# ⇒ 文本槽从此**只有** aliyun 三账号轮转 qwen3.8-flash; 三个都不可用时 call_chain
#   抛 LLMChainExhausted 并逐条列出原因(明确失败, ⛔ 不静默降级)。
# 下次到期: 2026-10-28 是最后一个不超龄日, 10-29 起 test_registry_audit_date_is_not_stale 变红。
#
# ── 2026-11-03 复审 (10-29 起 test_registry_audit_date_is_not_stale 红, main Python Gate 随之红) ──
# 证据: 47 上 `scripts/cron/probe-llm-registry.sh`(包 `python -m scripts.probe_llm_registry`,
#   key 从 .env.prod 注入, 不落盘不打印) 2026-11-03 00:12 CST 共探 8 条, ok 3 / 非 ok 5;
#   再用同一套 `_run()` 逐条取 HTTP 状态与响应头部(见下面 `_REGISTRY_AUDIT_PROBE`)。
# ⇒ 注册表**一条未增未删**(删 provider 由 Steve 定, 本轮只报告):
#   · 活: aliyun_a_vl qwen3.8-flash / qwen3.7-flash / deepseek-v4.1-flash(仓库专用)
#   · 🔴 新: aliyun_c_vl qwen3.8-flash 由 10-07 的 ok 200 变成 **400 Arrearage(账号欠费)** ——
#     不是额度, 是 aliyun_c 账号本身欠费; 链上表现是一跳 400 → 下一跳, 不计费。报 owner。
#   🔴 2026-11-03 Steve 裁定「我们不用 aliyun_c 了」: aliyun_c_vl 从注册表 / 全部链 / 探针整体下线,
#     链为 aliyun_a_vl → aliyun_b_vl → local_canada。.env.prod 的 LLM_ALIYUN_C_* 已注释, 代码不再读。
#   · 10-07 起仍 403 FreeTierOnly 的 4 条原样保留(aliyun_b_vl qwen3.8-flash, aliyun_a_vl
#     kimi-k3 / qwen3.8-27b / qwen3.8-max-0902), 仍待 owner 裁定。
# ⇒ 当前文本槽实际只剩 aliyun_a 一个账号能出内容; a 也耗尽时 call_chain 抛 LLMChainExhausted。
# 下次到期: 2026-11-24 是最后一个不超龄日, 11-25 起上述定时闸变红。
#
# ── 2026-11-12 复审 (LLM-PROVIDER-SWITCH, Steve 裁定「暂时全部停用阿里云的模型, 改用 OpenAI 和
#    Claude 的便宜模型」; 原因: 阿里云账号免费额度用尽, 11-07 起线上多次 403 Free quota exhausted,
#    warehouse_vl 整链 LLMChainExhausted) ──
# ⇒ 新增 openai / anthropic 两个**付费**账号(owner 2026-11-12 授权付费使用; 生产密钥须是不共享数据的
#   付费项目, 评测密钥不得上生产)。准入证据 = 当天本机评测密钥对合成内容的探针(见 `_REGISTRY_AUDIT_PROBE`)。
# ⇒ 同日 Steve 改口:「长期是阿里云模型配合本地模型」—— 阿里云**不停**; 本地够用的槽本地优先(实测见
#   `_LOCAL_FIRST_SLOTS`), 付费两家默认不进链(见 `_PAID_ACCOUNTS`)。aliyun_b 当天 403(额度用尽),
#   要 Steve 在控制台开按量付费, 代码不处理。
#
# ── 2026-11-25 复审 (B467, Steve 定「不用 aliyun 的 qwen3.8 flash 做任何事情, 只用当前还有的 A 和 C 的免费额度的模型」) ──
# 证据: ① Steve 11-20 贴的百炼控制台免费额度(A、C 各型号余量与到期日);
#       ② 11-25 22:15 与 22:2x 在 47 上用生产参数直调, A、C 都 200 且内容正确(见 `_REGISTRY_AUDIT_PROBE`);
#       ③ Steve 11-25 口头确认 A、C 两个账号「用完即停」都开着(没有截图)。额度用完预期 403 → 换下一跳。
# 加 8 条(4 个型号 × A、C 两个账号)。
# 删: qwen3.8-flash / qwen3.7-flash 全部; B 账号全部(含 decision-model-preview); A 账号没有免费额度的 kimi-k3 /
#     qwen3.8-27b / qwen3.8-max-0902(后者 11-25 早上在 A 上 403)。
# 仓库识图的两个开关(LLM_WAREHOUSE_V41_ENABLED / LLM_WAREHOUSE_CANDIDATES_ENABLED)原来守的是付费调用, 现在只有
# 免费额度 + 到期硬拒, 不再需要, 已删, 变量不再读取。
# 下次到期: 2026-12-13 deepseek-v4.1-flash 到期; 2026-12-16 是复审最后一个不超龄日。
#
# 2026-12-17 复审 (REGISTRY-AUDIT-RENEW-1217/probe.log): 47 上 A/C 在册 5 项各一次，max_tokens=16。
# A/C kimi-k3.1-pro、C qwen3.8-max-0902 均 403 insufficient_quota，移除。仓库识图默认无候选，推理槽仅本地。
# 12-17 GLM 复核（不传 enable_thinking）：47 A 12:04:45 +08 HTTP 403 insufficient_quota，移除；
# C 复用 B852-EXCEL-FINISH-1217 首次探测 200，保留 Choice 限制。其余账号与独立 35B 保留历史证据。
# 2027-01-07 为最后有效日，01-08 起超龄。
_REGISTRY_AUDIT_DATE = datetime.date(2026, 12, 17)
#: 注册表与独立 35B 授权的逐条证据(值是读数本身, ⛔ 不是布尔)。
#: 由 test_registry_audit_has_a_probe_reading_for_every_entry 钉住两件事:
#:   ① 键集合 == `_SAFE_MODELS` 与 `_QWEN4_35B_PAIRS` 的并集 —— 条目没有读数 ⇒ 红;
#:   ② `_REGISTRY_AUDIT_PROBE_DATE == _REGISTRY_AUDIT_DATE` —— **只推审计日期** ⇒ 红。
#: ⇒ 推日期必须同时换上新一轮的逐条读数, 「只推日期过闸」在结构上做不到不留痕。
_REGISTRY_AUDIT_PROBE_DATE = datetime.date(2026, 12, 17)
_REGISTRY_AUDIT_PROBE: Dict[Tuple[str, str], str] = {
    ("aliyun_c_vl", "glm-5.4"): "2026-12-17 12:03:29.263 +08 B852-EXCEL-FINISH-1217 local probe: HTTP 200, 14+16 tokens (reasoning only, empty content); stage decision only: 60 calls per Beijing day",
    ("aliyun_b_vl", "glm-5.4"): "Steve 12-14 confirmed free quota, not probed (quota reserved)",
    ("aliyun_a_vl", "qwen4-35b-a3b"): "2026-12-05 47: 200 ×5, logprobs 5/5, correct 5/5, p50/p95 385/435 ms; "
        "2026-12-11 47 CHAT: 403 (270 ms), probe stopped after one request",
    ("aliyun_c_vl", "qwen4-35b-a3b"): "2026-12-05 47: 200 ×5, logprobs 5/5, correct 5/5, p50/p95 409/538 ms",
    ("aliyun_b_vl", "qwen4-35b-a3b"): "2026-12-05 47: 200 ×5, logprobs 5/5, correct 5/5, p50/p95 504/559 ms",
    # ── 2026-11-12 新增(付费, owner 授权), 本机评测密钥 + 合成内容, 走生产管线
    #    (call_chain → _apply_slot_params → 适配层), 详见 PR 描述「探针」表 ──
    ("anthropic", "claude-haiku-5-5"): "ok 200 ×3/槽: chat 1.08s / insights 1.11s / reasoning 1.09s / chart·mapper 0.95·0.89s 合法 JSON / vl 0.96s 三标签全对 / 工具调用 0.93s / 流式首字 1.02s; decision 细选无 logprobs(按设计明确失败)",
    ("anthropic", "claude-sonnet-5-5"): "ok 200 ×3: warehouse_vl 1.31s 合法 JSON 三标签全对",
    ("openai", "gpt-5.4-nano"): "ok 200 ×3: chat 2.08s(最慢 2.64s), 流式首字 0.86s, 工具调用 1.26s",
    ("openai", "gpt-5.4-mini"): "ok 200 ×3: insights 1.05s / reasoning 0.99s / vl 1.04s / warehouse_vl 1.27s, 合法 JSON 三标签全对",
    ("openai", "gpt-4.1-mini"): "ok 200 ×3: chart·mapper 0.96s 合法 JSON / decision 读 logprobs 0.81s 首 token 正确",
    ("openai", "gpt-6-luna"): "ok 200 ×3: Decisions 单选 0.39s(最慢 0.91s), 原生概率正确选项 0.90",
    # ── 2026-11-30 (AI-DECISION-HOTFIX-1130) 降本40 在 47 上 max_tokens=1 直调, 各约 1M 免费额度 ──
    ("aliyun_b_vl", "qwen4-max"): "ok 200 (11-30, B key 标准端点 max_tokens=1)",
    ("aliyun_b_vl", "deepseek-v4.1-flash-1017"): "ok 200 (11-30, B key 标准端点 max_tokens=1)",
    ("aliyun_b_vl", "deepseek-v4.1-flash"): "ok 200 (11-30, B key 标准端点 max_tokens=1)",
    ("aliyun_b_vl", "kimi-k3.1-pro"): "ok 200 (11-30, B key 标准端点 max_tokens=1)",
    ("local_canada", "qwen3:8b"): "ok 200 ×5/项: chat 0.52s / mapper 0.81s / chart 0.92s 全对 / 工具 9/9 / 流式首字 0.16s; insights 8/10(1 次说错事实) / 粗选 4/8 目的 6/8 / 无 logprobs",
}
# 2026-08-09 三账号控制台截图 ∩ 生产探针(经 _apply_slot_params, 判据为非空
# content)全量核对。判据: 控制台显示有余量 ∩ 探针通过 —— 单边证据一律不收
# (探针 200 但控制台无余量的最危险: 可能是「用完即停」没覆盖它、其实在计费,
# glm-5.2 即因此三账号全删)。
#
# [SUPERSEDED — 2026-07-26 记录, 已被上面 08-09 的判据取代, 仅存档]
# (2026-07-26 用户逐账户控制台截图): 所拍 A/B/C 模型均已开启
# “免费额度用完即停”。这里只收录经任务能力筛选后的通用文本模型，不把
# OCR/VL/Math/Character/Code 专用 SKU 混入通用链。B/C 两账户的
# qwen3.7-flash-2026-07-15 与 qwen3.7-flash 均剩 1,000,000/1,000,000，
# 到期 2026-10-23；它们成为快速文本槽的主链和跨账户故障转移。
# 2026-08-09 重审推翻: 这两个 (aliyun_b, aliyun_c) 版本当天探针 403, 已从
# _SAFE_MODELS 整体移除, 只有 aliyun_a 的同名条目存活(见下方注册表 ~08-09
# 段落) —— 见 test_flash_quota_pair_retired_from_b_and_c_survives_only_on_a。
_REGISTRY_MAX_AGE_DAYS = 21  # staleness fail-safe: WARN + fall to minimal set beyond this
_FAR_FUTURE = datetime.date(2099, 1, 1)  # tencent/zhipu + missing dates sort last among safe

# Account bulk free-quota expiry (fallback sort-key for exhausted-ON DashScope models
# whose console row showed no own date). Beijing-time; server is cn-shanghai (CST) so
# datetime.date.today() aligns with DashScope's reset boundary.
_BULK_EXPIRY: Dict[str, datetime.date] = {
    "aliyun_a": datetime.date(2026, 7, 16),
}

_d = datetime.date

# ── 视觉能力登记表 (2026-09-15) ────────────────────────────────────────────
#
# 「这个 (账号, 模型) 真的看得见图片吗」**只有实测能回答**。
#
# 🔴 上一版判据是 `test_vl_chain_is_vision_only` 里的
#    `assert "vl" in model or model == "glm-4.6v"` —— 一个**按名字**猜的代理判据。
#    它有两个方向的错: ① `qwen3.8-flash` 是多模态的, 名字里却没有 `vl`(假阴性,
#    本次就撞上了); ② 任何叫 `xxx-vl-yyy` 的东西都能进, 哪怕它在这个账号上 403
#    (假阳性)。**名字不是能力的证据。**
# ⇒ 换成一张带证据的登记表: 想往 VL 池里加候选, 就得在这里写下探针日期与结论。
#   值是那条证据本身, ⛔ 不是 True/False —— 布尔值记不住「凭什么」。
_VISION_VERIFIED: Dict[Tuple[str, str], str] = {
    # ── 2026-11-12 (LLM-PROVIDER-SWITCH): 合成仓库示意图(冷藏区框 / 1号货架 / 入口三角, 480x320 PNG),
    #    要求只输出 JSON 标签列表; 三次中位延迟, 三个标签全部识别 ──
    ("anthropic", "claude-haiku-5-5"):
        "2026-11-12 评测密钥合成图探针 3/3 HTTP 200, 中位 0.97s; 合法 JSON, 三标签全对。VL 链头。",
    ("anthropic", "claude-sonnet-5-5"):
        "2026-11-12 评测密钥合成图探针 3/3 HTTP 200, 中位 1.23s; 合法 JSON, 三标签全对。warehouse_vl 链头(更强)。",
    ("openai", "gpt-5.4-mini"):
        "2026-11-12 评测密钥合成图探针 3/3 HTTP 200, 中位 1.28s (reasoning_effort=none); 合法 JSON, 三标签全对。",
    ("openai", "gpt-4.1-mini"):
        "2026-11-12 评测密钥合成图探针 3/3 HTTP 200, 中位 0.94s; 合法 JSON, 三标签全对。",
    # ── 2026-11-25 (B467) A、C 免费额度模型: 四张合成图, 判据 = 每个标注 / 字段逐字读对 ──
    ("aliyun_a_vl", "qwen4-max"):
        "2026-11-25 47 直调合成图(仓库平面图 / 耳标 / 标签 / 电子秤) 8/8 次 HTTP 200, 40/40 字段全对, 1.4–3.0s, 直接给裸 JSON。链头。",
    ("aliyun_c_vl", "qwen4-max"):
        "2026-11-25 47 直调合成图(仓库平面图 / 耳标 / 标签 / 电子秤) 前两张图 4/4 次 HTTP 200, 字段全对。",
    ("aliyun_a_vl", "deepseek-v4.1-flash-1017"):
        "2026-11-25 47 直调合成图(仓库平面图 / 耳标 / 标签 / 电子秤) 8/8 次 HTTP 200, 40/40 字段全对, 0.8–1.5s; 有时用 ```json 包起来。",
    ("aliyun_c_vl", "deepseek-v4.1-flash-1017"):
        "2026-11-25 47 直调合成图(仓库平面图 / 耳标 / 标签 / 电子秤) 前两张图 4/4 次 HTTP 200, 字段全对。",
    ("aliyun_a_vl", "kimi-k3.1-pro"):
        "2026-11-25 47 直调合成图(仓库平面图 / 耳标 / 标签 / 电子秤) 8/8 次 HTTP 200, 40/40 字段全对, 1.8–2.9s。",
    ("aliyun_c_vl", "kimi-k3.1-pro"):
        "2026-11-25 47 直调合成图(仓库平面图 / 耳标 / 标签 / 电子秤) 前两张图 4/4 次 HTTP 200, 字段全对。",
    ("aliyun_a_vl", "deepseek-v4.1-flash"):
        "2026-11-25 47 直调合成图(仓库平面图 / 耳标 / 标签 / 电子秤) 前两张图 4/4 次 HTTP 200, 字段全对; 只登记, 不进缺省链(12-13 到期)。",
    ("aliyun_c_vl", "deepseek-v4.1-flash"):
        "2026-11-25 47 直调合成图(仓库平面图 / 耳标 / 标签 / 电子秤) 8/8 次 HTTP 200, 40/40 字段全对, 0.7–1.6s; 只登记, 不进缺省链(12-13 到期)。",
    # ── 2026-12-11 (VL-FREE-1211): A、C 的 kimi 额度用完, 识图槽整链失败。生产在用型号, 每个组合只探 1 次 ──
    ("aliyun_c_vl", "qwen4-35b-a3b"):
        "2026-12-11 47 直调合成送货单图(3 行英文数字, 420x150 PNG) 1/1 次 HTTP 200, 三行逐字全对, image_tokens=67, 0.95s。只验过读字。",
    ("aliyun_b_vl", "qwen4-35b-a3b"):
        "2026-12-11 47 直调合成送货单图(3 行英文数字, 420x150 PNG) 1/1 次 HTTP 200, 三行逐字全对, image_tokens=67, 0.80s。只验过读字。",
}

# ── 读概率能力登记表 (2026-10-02, SLOT.DECISION) ──────────────────────────
#
# 「这个 (账号, 模型) 会不会返回 top_logprobs」**只有实测能回答**, 而且它不支持时
# 是**静默**的: 返回 200, 只是没有 logprobs 字段(百炼文档的支持列表与实测对不上,
# 2026-10 评测里多数旧快照就是这样)。⇒ 与 `_VISION_VERIFIED` 同一个做法:
# 想进 DECISION 槽, 先在这里写下探针日期与结论。值是证据本身, ⛔ 不是布尔值。
#
# 探针: max_tokens=1 + logprobs/top_logprobs=5 + 前缀续写「答案：」(partial),
# 关思考, 4 选项字母题, 每组合 5 次, prod 服务器本机经各账号自己的 key。
_LOGPROB_VERIFIED: Dict[Tuple[str, str], str] = {
    ("aliyun_a_vl", "qwen4-35b-a3b"): "Steve 12-05 定直接用，未做题量评测；到期 2027-03-05",
    ("aliyun_c_vl", "qwen4-35b-a3b"): "Steve 12-05 定直接用，未做题量评测；到期 2027-03-05",
    ("aliyun_b_vl", "qwen4-35b-a3b"): "Steve 12-05 允许先兜底；B 免费额度，非不限量；未做题量评测；到期 2027-03-05",
    # 2026-11-12: OpenAI 推理型号(gpt-5.4-*)在 max_completion_tokens=1 下 400(推理 token 占预算),
    #    gpt-6-luna 直接 400「logprobs not supported」; Claude 没有 logprobs。只有 gpt-4.1-mini 合格。
    #    意图细选的主路径已改成 Luna Decisions(原生全选项概率, 见 `call_openai_decision`),
    #    本表只服务它失败时的回退。
    ("openai", "gpt-4.1-mini"):
        "2026-11-12 评测密钥探针 3/3 HTTP 200, max_tokens=1 + top_logprobs=5, 首 token 是正确选项字母; "
        "中位 0.67s。⚠️ 不接受 DashScope 的 assistant partial 前缀 —— 由 `_normalize_payload_for_provider` 去掉。",
    # ── 2026-11-25 (B467): 生产同一套提示词, E 线开发题(合成), 每题两次(选意图 + 判动作)。逐项读数见 PR 描述。
    ("aliyun_a_vl", "deepseek-v4.1-flash-1017"):
        "2026-11-25 47 直调 220/220 有选项字母, p50 0.47s / p95 0.82s; 必须 temperature=1(见 `_LOGPROB_UNIT_TEMPERATURE_MODELS`)。链头。",
    ("aliyun_c_vl", "deepseek-v4.1-flash-1017"):
        "2026-11-25 47 直调 top_logprobs 可返回; 与 A 同一型号, 题量读数在 A 上做。",
    ("aliyun_a_vl", "deepseek-v4.1-flash"):
        "2026-11-25 47 直调 top_logprobs 可返回; 与 C 同一型号, 题量读数在 C 上做。",
    ("aliyun_c_vl", "deepseek-v4.1-flash"):
        "2026-11-25 47 直调 168/168 有选项字母, p50 0.44s / p95 0.55s; 必须 temperature=1。",
    ("aliyun_a_vl", "qwen4-max"):
        "2026-11-25 47 直调 top_logprobs 可返回; 与 C 同一型号, 题量读数在 C 上做。",
    ("aliyun_c_vl", "qwen4-max"):
        "2026-11-25 47 直调 180/180 有选项字母, p50 1.17s / p95 1.58s; temperature 0 下概率正常。",
    # 2026-11-30 (AI-DECISION-HOTFIX-1130): B 恢复, 与 A/C 同一型号; 降本40 47 上 max_tokens=1 实测 200。
    ("aliyun_b_vl", "qwen4-max"):
        "2026-11-30 47 B key max_tokens=1 HTTP 200; 读概率读数沿用 C 同型号。",
    ("aliyun_b_vl", "deepseek-v4.1-flash-1017"):
        "2026-11-30 47 B key max_tokens=1 HTTP 200; 读概率读数沿用 A 同型号(temperature=1)。",
}
# 链序(人写): 快且稳的在前。只有同时在 `_LOGPROB_VERIFIED` 里的才进池。
_LOGPROB_ORDER: List[Tuple[str, str]] = [
    ("aliyun_a_vl", "qwen4-35b-a3b"),
    ("aliyun_c_vl", "qwen4-35b-a3b"),
    ("aliyun_b_vl", "qwen4-35b-a3b"),
    ("openai", "gpt-4.1-mini"),
    ("aliyun_a_vl", "deepseek-v4.1-flash-1017"),
    ("aliyun_c_vl", "deepseek-v4.1-flash-1017"),
    ("aliyun_a_vl", "deepseek-v4.1-flash"),
    ("aliyun_c_vl", "deepseek-v4.1-flash"),
    ("aliyun_a_vl", "qwen4-max"),
    ("aliyun_c_vl", "qwen4-max"),
]

# DECISION 槽的**生成型**候选(粗选短 JSON / 交际目的 JSON)。2026-11-12: 细选读概率之外, 同一个槽还
# 承担两次短 JSON 生成; 只放读概率候选时, OpenAI 一家故障就整槽全挂。⇒ 追加 Claude Haiku 作另一家兜底。
# ⚠️ 它**没有** logprobs: 细选(choose)走到它时 body_validator 判 no_option_letter 并明确失败, 不会编概率。
_DECISION_GENERATIVE_TAIL: List[Tuple[str, str]] = [
    ("anthropic", "claude-haiku-5-5"),
]

# 阿里云免费额度白名单，成员以 AI-DECISION-HOTFIX-1130 为准。
# 每个型号只在这里登记路由类别与到期日。到期当天起拒绝发送。
# B 的到期日沿用热修，实际控制台日期待核。工作空间模型使用 SystemOne。
# glm-5.4 free quota: Steve 12-14 confirmed. TODO verify console expiries (30-day cap).
DECISION_ALIYUN_ALLOWLIST: Dict[str, Dict[str, Tuple[str, Optional[datetime.date]]]] = {
    "aliyun_a_vl": {},  # 仍须识别账号，独立 35B 授权不进通用白名单。
    "aliyun_b_vl": {
        "glm-5.4": ("compatible", _d(2027, 1, 13)),
        "qwen4-max": ("compatible", _d(2027, 2, 14)),
        "kimi-k3.1-pro": ("compatible", _d(2027, 2, 2)),
        "deepseek-v4.1-flash-1017": ("compatible", _d(2027, 1, 17)),
        "deepseek-v4.1-flash": ("compatible", _d(2026, 12, 13)),
        "decision-model": ("workspace", None),
    },
    "aliyun_c_vl": {
        "glm-5.4": ("compatible", _d(2027, 1, 13)),
        "decision-model": ("workspace", None),
    },
}

# Free-quota grants shared by action logprobs and the CHAT/EXTRACTION text fallback.
_QWEN4_35B_PAIRS = {
    ("aliyun_a_vl", "qwen4-35b-a3b"): _d(2027, 3, 5),
    ("aliyun_c_vl", "qwen4-35b-a3b"): _d(2027, 3, 5),
    ("aliyun_b_vl", "qwen4-35b-a3b"): _d(2027, 3, 5),
}
# A returned 403 on both 12-11 text probes. Its action-logprob grant is separate.
_QWEN4_35B_TEXT_PAIRS = [pair for pair in _QWEN4_35B_PAIRS if pair[0] != "aliyun_a_vl"]
# 12-11 (VL-FREE-1211): 识图槽的回落只收带图实测过的组合(见 `_VISION_VERIFIED`), 顺序同文本回落: C → B。
_QWEN4_35B_VISION_PAIRS = [pair for pair in _QWEN4_35B_TEXT_PAIRS if pair in _VISION_VERIFIED]
# 12-11 (CHART-SLOT-FREE-1211): CHART / MAPPER 的严格 JSON 档(关思考 + json_object + temperature 0 + seed 1234)
# 在 47 上各探 C、B 一次, 请求体由本文件 `_apply_slot_params` 生成: 真实工厂图表规划提示词(合成目录)
# C 200 1106 ms / B 200 1324 ms, 真实字段映射提示词(合成字段) C 200 3839 ms / B 200 4339 ms;
# 4/4 严格 json.loads 通过, 规划器 content_validator 接受且选中正确候选, mapper 解析为 llm 且字段全在标准表内。
# A 不进(12-11 文本探针 403)。顺序同文本回落: C → B。
_QWEN4_35B_STRICT_JSON_PAIRS = list(_QWEN4_35B_TEXT_PAIRS)

# 决策槽 chat 形状的阿里云回落顺序(工作空间决策模型 ①② 不走 chat 链, 见 `ALIYUN_DECISION_PAIRS`):
#   ③ B qwen4-max → ④ B deepseek-v4.1-flash-1017 → ⑤ kimi-k3.1-pro B。
# 形状: ③④ 在 `_LOGPROB_VERIFIED` 里, 读首 token logprobs 的调用(qwen_act / choose_qwen)只用它们;
#       ⑤ 没有读概率实测, 只服务生成短 JSON 的调用(request_purpose / shortlist / understand)。
# B855 2026-12-16: qwen4-35b-a3b A/B/C 配额耗尽 (A 仅动作池, C/B 也供短 JSON)。
# 由 _quota_should_skip 按账号和模型跳过, 配额恢复后保留原顺序。
_DECISION_ALIYUN_ORDER: List[Tuple[str, str]] = [
    ("aliyun_b_vl", "qwen4-max"),
    ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
    ("aliyun_b_vl", "kimi-k3.1-pro"),
]


#: B 账号的逻辑名(含旧名 aliyun_b); 计费闸对它们只认 `DECISION_ALIYUN_ALLOWLIST["aliyun_b_vl"]`。
_B_ACCOUNT_NAMES: frozenset = frozenset({"aliyun_b", "aliyun_b_vl"})
_CHOICE_PAIR: ContextVar[Optional[Tuple[str, str]]] = ContextVar("choice_pair", default=None)
STAGE_DECISION_PAIR = ("aliyun_c_vl", "glm-5.4")
_ACTION_LOGPROB_CONTEXT: ContextVar[bool] = ContextVar("action_logprob_pool", default=False)
REQUEST_PURPOSE_CALL: ContextVar[bool] = ContextVar("request_purpose_call", default=False)


def _in_decision_allowlist(pair: Tuple[str, str]) -> bool:
    return pair[1] in DECISION_ALIYUN_ALLOWLIST.get(pair[0], {})


def _decision_pool() -> List[Tuple[str, str]]:
    """DECISION 槽池 = 付费读概率候选(仅可选启用时进链) + 白名单内阿里云顺序 + 另一家生成型兜底。"""
    paid = [p for p in _LOGPROB_ORDER if p[0] in _PAID_ACCOUNTS and p in _LOGPROB_VERIFIED]
    # 12-11 (DECISION-JSON-FREE-1211): 短 JSON 调用(request_purpose / shortlist / understand / read_set)的免费尾巴:
    # C → B qwen4-35b-a3b(同 `_QWEN4_35B_STRICT_JSON_PAIRS`, 到期 2027-03-05), 排在付费兜底(Haiku)之前。
    # ⛔ 不给读概率调用: `call_chain` 对带 logprobs 的请求在非动作上下文里把它们摘掉(见那里)。
    return (paid + [p for p in _DECISION_ALIYUN_ORDER if _in_decision_allowlist(p)]
            + list(_QWEN4_35B_STRICT_JSON_PAIRS) + _DECISION_GENERATIVE_TAIL)

# ── 账号停用 (2026-11-12, Steve 裁定「暂时全部停用阿里云的模型」) ──────────────────────
# 条目、能力登记、provider 映射**全部保留**(删条目不删机制, 见 08-15 的教训), 只在两处生效:
#   ① `_build_chain` 把这些账号从每个槽的链里滤掉;
#   ② `_refuse_reason` 对它们返回 "provider_disabled"(调用方用 chain= 点名也发不出去)。
# 恢复 = 从这里删掉账号 + 当天重新探针 + 更新 `_REGISTRY_AUDIT_PROBE`。
# 🔴 2026-11-12 同日改口(Steve:「长期是阿里云模型配合本地模型」): 阿里云**恢复**, 本集合清空。
#    机制保留 —— 以后要停某个账号, 往这里加名字即可(由 test_disabled_account_mechanism_still_works 钉住)。
# 2026-11-25 Steve 定(B467): 阿里云只用 A、C ⇒ B 账号停用(两个逻辑名都停)。
# 2026-11-30 (AI-DECISION-HOTFIX-1130) Steve: 阿里云 B 恢复可用 ⇒ 本集合清空; 机制照旧(测试用假账号名钉住)。
#   B 只放进 `DECISION_ALIYUN_ALLOWLIST` 里登记的型号, 不因恢复账号而放宽到别的型号。
_DISABLED_ACCOUNTS: frozenset = frozenset()


def _cloud_enabled(slot_name: Optional[str]) -> bool:
    return decision_cloud_enabled() if slot_name == "decision" else aliyun_enabled()


def _account_disabled(account: str, slot_name: Optional[str] = None) -> bool:
    return account in _DISABLED_ACCOUNTS or (account.startswith("aliyun") and not _cloud_enabled(slot_name))


# ── 付费两家 (OpenAI / Anthropic) 是**可选启用**的, 默认不进任何链 (Steve 2026-11-12) ─────────────
# 它们在产品里不是常规生成模型(是训练用的老师); 唯一计划内的用途是意图细选的 GPT-6 Luna。
# prod 47 在国内直连不通, 必须经 `LLM_EGRESS_PROXY`(加拿大 mini 出口)。⇒ 启用条件:
#   · Luna 细选 (`call_decision_choice`):  LLM_EGRESS_PROXY 已配 且 LLM_OPENAI_API_KEY 非空
#   · 生成链里的付费备选(追加在阿里云+本地之后): 以上 且 LLM_PAID_GENERATIVE=1
# 没配时链与「阿里云 + 本地」完全一致(golden 快照钉住)。
_PAID_ACCOUNTS: frozenset = frozenset({"openai", "anthropic"})


def _paid_provider_enabled(account: str) -> bool:
    """出口已配且该家 key 非空。读 env(不缓存), 由调用方决定何时求值。"""
    if account not in _PAID_ACCOUNTS:
        return False
    if not (os.getenv("LLM_EGRESS_PROXY") or "").strip():
        return False
    key_env = {"openai": "LLM_OPENAI_API_KEY", "anthropic": "LLM_ANTHROPIC_API_KEY"}[account]
    return bool((os.getenv(key_env) or "").strip())


def _paid_generative_enabled(account: str) -> bool:
    return _paid_provider_enabled(account) and (os.getenv("LLM_PAID_GENERATIVE") or "").strip() == "1"


def decision_choice_enabled() -> bool:
    """意图细选能不能先问 Luna(有出口 + 有 key)。没有 -> 直接走阿里云 qwen 读概率链。"""
    from common.stage_decision import requested
    return not requested() and _paid_provider_enabled(DECISION_CHOICE_PAIR[0])


def decision_choice_available() -> bool:
    """Luna 此刻能不能用: 已启用且没有处在额度耗尽跳过期。不能用 -> 决策调用先回落工作空间决策模型 ①②。"""
    return decision_choice_enabled() and not _quota_should_skip("/".join(DECISION_CHOICE_PAIR))


# ── 本地优先 (Steve 2026-11-12:「本地模型够用的地方优先用本地」) ───────────────────────────────
# 只放**实测胜任**的槽 —— 2026-11-12 在 47 上经本分支路由、合成内容、每项 5 次(INSIGHTS 10 次)实测:
#   CHAT 文本 5/5 0.52s · MAPPER 字段映射全对 5/5 0.81s · CHART 合法 JSON 且坐标轴对 5/5 0.92s
#   (阿里云 qwen3.8-flash 同题: 1.17s / 0.92s / 0.81s, 全对)。SIMPLE_TEXT 与 CHAT 同档。
# ⛔ 不放的槽与理由(同一轮读数):
#   INSIGHTS 10 次里 1 次说错事实(「9 月销量峰值」, 真值 11 月), 阿里云 10/10 无错 ⇒ 阿里云第一;
#   REVIEW / REASONING 同属长篇解读档, 跟随 INSIGHTS; DECISION 粗选 top3 4/8、交际目的 6/8
#   (阿里云 8/8、8/8), mini 代理丢弃 logprobs ⇒ 仅作 DECISION 短 JSON 末跳; VL / WAREHOUSE_VL 本地没有看图模型。
_LOCAL_FIRST_SLOTS: frozenset = frozenset()  # 在 SLOT 定义之后填, 见下方 _LOCAL_FIRST_SLOT_NAMES
# 2026-12-01 Steve 定: 三个槽保持本地优先；27B 可选进 CHAT/EXTRACTION/INSIGHTS，14B Aurora 隔离、4B 跳过。
_LOCAL_FIRST_SLOT_NAMES: Tuple[str, ...] = ("simple_text", "chart", "mapper")
_LOCAL_PAIR: Tuple[str, str] = ("local_canada", "qwen3:8b")
_LOCAL_27B_MODEL = (os.getenv("LLM_LOCAL_27B_MODEL") or "").strip()
_LOCAL_27B_PAIR = ("local_canada", _LOCAL_27B_MODEL) if _LOCAL_27B_MODEL else None
# The opt-in, on-demand chart gateway has its own fixed local pair. Keeping it
# out of the general registry also keeps unattended registry inference off Aurora.
_AURORA_CHART_PAIR: Tuple[str, str] = ("aurora_chart", "qwen3:14b")
CHART_PLAN_ATTEMPT_TIMEOUT_SECONDS = 15.0
CHART_PLAN_CHAIN_TIMEOUT_SECONDS = 18.0
CHART_PLAN_BACKGROUND_ATTEMPT_TIMEOUT_SECONDS = 52.0
CHART_PLAN_BACKGROUND_CHAIN_TIMEOUT_SECONDS = 56.0

# 付费账号的标价(美元 / 百万 token, 输入, 输出; 2026-11-12 官方定价页)。用途: ① 日费用估算;
# ② 计费护栏 —— test_paid_models_stay_in_the_cheap_tier 钉住「任何付费条目单价不超过上限」,
# 往注册表里塞一个贵型号会当场红。Luna 用于 Decisions(只计输入)。
_PRICE_PER_MTOK: Dict[Tuple[str, str], Tuple[float, float]] = {
    ("anthropic", "claude-haiku-5-5"): (0.10, 0.50),
    ("anthropic", "claude-sonnet-5-5"): (2.00, 10.00),
    ("openai", "gpt-5.4-nano"): (0.20, 1.25),
    ("openai", "gpt-5.4-mini"): (0.75, 4.50),
    ("openai", "gpt-4.1-mini"): (0.40, 1.60),
    ("openai", "gpt-6-luna"): (0.10, 0.50),
}

# VL 槽位的候选链**可配**(Steve 2026-09-15 定的机制, 2026-11-12 改成「账号/模型」对的列表):
# 换模型/调顺序 = 改 `.env.prod` 一行 + 重启, ⛔ 不用改代码、不用重新发版。
#
#   LLM_VL_CHAIN  缺省见 `_VL_DEFAULT_CHAIN`   (逗号分隔, 按书写顺序; 付费两家只在启用时可选)
#
# 2026-11-12: 原来的 LLM_VL_ACCOUNTS + LLM_VL_MODEL 只能表达「多个账号轮转同一个模型」(阿里云三账号
#    轮转同一型号的形状); 两家供应商各用各的型号时它表达不了 ⇒ 换成一个变量。旧的两个变量
#    **不再读取**(发布前从 .env.prod 删掉, 见 PR 的配置清单)。
#
# VL 的环境变量覆盖只收已登记视觉能力的组合。Aliyun 组合还必须通过 c2 账户型号白名单，
# 无效的 Aliyun 配置会在启动构建时失败。
# ⇒ 没有任何组合选得中时, VL 池**留空**并 ERROR 日志点名,
#   表现是「VL 无候选」这条**明确失败**路径, ⛔ 不是静默降级。
_ALIYUN_FREE_QUOTA = {
    (account, model): expiry
    for account, models in DECISION_ALIYUN_ALLOWLIST.items()
    for model, (category, expiry) in models.items()
    if category == "compatible"
}


# 12-11 FREE-CHAIN-1211-r2 (PHASE 1b): INSIGHTS / REVIEW 与 CHAT / EXTRACTION 共用同一份 35B 授权。
# 12-11 (CHART-SLOT-FREE-1211): CHART / MAPPER 的严格 JSON 档已在 35B 上实测(见 `_QWEN4_35B_STRICT_JSON_PAIRS`),
# 接在 8B 之后(两槽仍本地优先, 8B 在链头)。
# 不进的槽: SIMPLE_TEXT(本地优先, 未测); DECISION / 识图槽另有登记表。
_QWEN4_TEXT_FALLBACK_SLOTS: frozenset = frozenset({"chat", "extraction", "insights", "review", "chart", "mapper", "decision"})


def _is_qwen4_text_fallback(slot_name: Optional[str], pair: Tuple[str, str]) -> bool:
    if slot_name == "vl":
        # 只读过字(送货单 / 扫描件); 仓库识图要认货架和区域, 没测过, 不进 warehouse_vl。
        return pair in _QWEN4_35B_VISION_PAIRS
    return slot_name in _QWEN4_TEXT_FALLBACK_SLOTS and pair in _QWEN4_35B_TEXT_PAIRS


def _validate_free_quota_chain(source: str, pairs: List[Tuple[str, str]]) -> None:
    for position, pair in enumerate(pairs, 1):
        account, model = pair
        if not account.startswith("aliyun"):
            continue
        registered = pair in _ALIYUN_FREE_QUOTA or _is_qwen4_text_fallback(source, pair)
        if not registered or is_paid_denied(model):
            raise ValueError(f"{source}: Aliyun entry {position} is outside the free-quota allowlist")


_FREE_VISION = [pair for pair in _ALIYUN_FREE_QUOTA if pair in _VISION_VERIFIED]
_VL_DEFAULT_CHAIN = ",".join(f"{account}/{model}" for account, model in _FREE_VISION)


def _parse_pairs(raw: str) -> List[Tuple[str, str]]:
    pairs: List[Tuple[str, str]] = []
    for item in raw.split(","):
        acct, sep, model = item.strip().partition("/")
        if sep and acct.strip() and model.strip():
            pairs.append((acct.strip(), model.strip()))
    return pairs


_VL_CHAIN: List[Tuple[str, str]] = _parse_pairs(
    (os.getenv("LLM_VL_CHAIN") or "").strip() or _VL_DEFAULT_CHAIN)


def _vl_pool() -> List[Tuple[str, str]]:
    """按 env 选出 VL 候选链(**保持 env 给的顺序**)。

    ⚠️ 顺序在这里就是**最终顺序**: VL 在 `_NO_TEXT_TAIL_SLOTS` 里不追加文本地板,
       而 `_build_chain` 的排序键对这几条完全平手(到期日都是 None、都没有能力表读数)
       ⇒ 稳定排序原样保留这里的书写顺序。由 test_vl_chain_is_two_vendors_fastest_first 钉住。

    选不出来就返回空池(明确失败), ⛔ 不猜、⛔ 不降级。
    """
    _validate_free_quota_chain("LLM_VL_CHAIN", _VL_CHAIN)
    usable = [p for p in _VL_CHAIN if p in _VISION_VERIFIED and p[0] not in _DISABLED_ACCOUNTS
              and not is_paid_denied(p[1])
              and (p[0] not in _PAID_ACCOUNTS or _paid_generative_enabled(p[0]))]
    if usable:
        skipped = [f"{a}/{m}" for a, m in _VL_CHAIN if (a, m) not in usable]
        if skipped:
            # 部分命中也要出声: 「配了 2 个只接上 1 个」与「配了 1 个」在链上同形。
            logger.warning(
                "[llm_router] VL: %d/%d 个候选可用; 未登记视觉能力或已停用因而跳过: %s",
                len(usable), len(_VL_CHAIN), ", ".join(skipped),
            )
        return usable
    if not _VL_CHAIN:  # 12-17 默认池为空；普通 VL 另有独立 35B 授权。
        return []
    logger.error(
        "[llm_router] VL 槽位没有候选: LLM_VL_CHAIN=%r 里没有任何组合在视觉能力登记表里(或都已停用)。"
        " 已登记: %s。/api/llm/vision 会以「All providers exhausted for vl」明确失败,"
        " ⛔ 不会降级给文本模型。",
        ",".join("%s/%s" % p for p in _VL_CHAIN),
        ", ".join("%s/%s" % p for p in sorted(_VISION_VERIFIED)),
    )
    return []

_SAFE_MODELS: Dict[Tuple[str, str], Optional[datetime.date]] = {
    # ══ 2026-11-12 OpenAI / Anthropic (付费, Steve 授权; LLM-PROVIDER-SWITCH) ═══════════
    # ⛔ 计费前提与阿里云不同: 这里没有「免费额度用完即停」, 每次 200 都按量计费。
    #    护栏是: ① 只有这张表里的 (账号, 模型) 能被调用(写错的型号名被 `_refuse_reason` 拒);
    #    ② 只收便宜档(单价见 `_PRICE_PER_MTOK`, 由测试钉住上限); ③ 账号余额/月度上限在
    #    OpenAI / Anthropic 控制台设(生产项目建议设月上限), 超限 429/400 → 本文件按额度耗尽处理。
    # None = 无到期概念(付费), 不是「额度未知」。
    ("anthropic", "claude-haiku-5-5"): None,
    ("anthropic", "claude-sonnet-5-5"): None,   # 仅 warehouse_vl 链头(仓库图要更强的识图)
    ("openai", "gpt-5.4-nano"): None,
    ("openai", "gpt-5.4-mini"): None,
    ("openai", "gpt-4.1-mini"): None,           # 非推理: 严格 JSON / temperature 0 / logprobs 都原生支持
    ("openai", "gpt-6-luna"): None,             # 只走 Decisions API(`call_openai_decision`), 不进任何 chat 链
    **_ALIYUN_FREE_QUOTA,
    # 2026-11-03 本地模型兜底(Steve:「换模型 用aurora或者加拿大macmini的模型」→ 加拿大 Mac mini):
    # 自有机器上的 ollama qwen3:8b, 经 47 loopback:11437 反向隧道 + bearer 代理。
    # 没有计费面(None = 无到期概念, 不是「额度未知」): 机器离线时请求在连接层失败 → 下一跳 /
    # LLMChainExhausted, ⛔ 不会落到任何付费端点。数据不出我们自己的机器。
    ("local_canada", "qwen3:8b"): None,
    **({_LOCAL_27B_PAIR: None} if _LOCAL_27B_PAIR else {}),
    # ══ 2026-10-07 三类账号出局 ════════════════════════════════════
    # 原在此处的 aistore ×3(09-13 真额度到期)、deepseek 官方 ×2(2026-11-15 是自设
    # 复审点, 按量付费)、zhipu glm-4.5-air(无到期日的文本地板)全部删除 ——
    # 复审读数与裁定见文件上方 `_REGISTRY_AUDIT_DATE` 处。旧条目与其日期语义说明
    # 在 git 历史里(本 commit 的父提交)。
    # ⛔ 加回任何一条 = 同时改 tests/test_llm_router_registry.py 的冻结表与
    #    test_llm_router_fallback.py::test_the_deleted_accounts_are_really_gone ——
    #    那一步必须是显式的, 并带当天探针读数。

    # ══ 2026-08-15 账号收敛 (历史, 已被 10-07 再次收敛取代) ═══════════════
    # owner 裁定:「暂时限制用 ai store 和 deepseek 还有 zhipu, **后面我有要求
    # 的时候我们再说**」。⇒ 删掉 aliyun_a/b/c、aliyun_a_deepseek、tencent、ark
    # 六个账号的**条目**(19 条), 留 aistore 3 + deepseek 2 + zhipu 1。
    #
    # ⛔ **删的是条目, 不是机制**: DashScope 的 enable_thinking 双开关、
    #    _TOKENHUB_* 四个常量、_ARK_DISABLE_THINKING、三个 _*_ONLY 集合、
    #    以及 _apply_slot_params 里 ark/tencent 两个分支**全部保留**。
    #    它们每次调用都过, 删了不省什么; 而**删机制的账是在重新要用的时候才结**
    #    —— #580 删 deepseek 时注释写「entire removal was 1 file」, 这次加回来
    #    才发现少了 thinking 注入那一半, 差点 DOA。
    #
    # 删除依据(2026-08-15 实测, 真实 T3 prompt + 各槽自己的 profile):
    #   ark/doubao-seed-2-0-code-preview-260215   0/2 全死(quota + 严格JSON下 http400)
    #   tencent/deepseek-v4-flash-202605          0/2 全死(quota)
    #   tencent/minimax-m2.7                      活, 但 12.58~15.90s ——
    #                                             在 6.0s 单跳预算的槽上只会烧满
    #                                             6 秒再交棒, 从不真正应答
    #   tencent/mimo-v2.5-pro                     活, 18.72s(同上)
    #   aliyun 在池 5 条                          全活, 但 6.06~16.51s, 且**只服务
    #                                             SLOT.REASONING 一个槽**
    #   aliyun 纯死重 4 条                        不在任何链上(3 个是 OCR SKU)
    # ⚠️ 上面那 5 条 aliyun「全活」—— 删它们不是因为死了, 是因为**慢且只服务一个
    #    槽**, 而那个槽现在由 aistore/deepseek/zhipu 覆盖(A1)。
    #
    # ══ 2026-08-13 全量重审 ════════════════════════════════════════
    # 判据不变: 控制台显示有余量 ∩ 生产探针非空 content。单边证据一律不收 ——
    # 探针 200 但控制台无余量的最危险: 那说明「免费额度用完即停」没覆盖它,
    # 那个 200 可能是真在计费。顺序无意义, 链顺序由 _build_chain 算。
    #
    # 🔴 昨天(08-12)双证通过的 30 条, 今天实测 **21 条已死**(403/402/429), 其中
    #    包括 _MINIMAL_SAFE_SET 的三根支柱 qwen3.8-max —— 它到期日 11/01、三账号
    #    各 100 万额度, 是全表跑道最长的条目。
    #    判据: **到期日只说「什么时候一定没」, 不说「今天还有没有」。** 跑道长
    #    不等于明天还在; 存活性必须每轮实测, 不能从到期日推。
    #
    # 🔴 更该记的是**地板自己死在地板位上**: _TEXT_TAIL 排最前的两条快地板
    #      ark/deepseek-v4-flash-ga-260731 → 429 TooManyRequests
    #      tencent/hy3                     → 402 gateway_error (Payment Required)
    #    它们昨天刚以「0.8s / 1.0s 快地板」的身份加进来, 24 小时后双双死亡。
    #    地板排在链尾, 只有前面全挂时才会被走到 —— 所以它坏了最不容易被发现,
    #    而它坏的那天恰恰就是最需要它的那天。**地板的存活性要和池内候选一样每轮量。**
    #
    # 📌 owner 三张控制台截图(A 4 / B 2 / C 4)与探针**零分歧**: 截图外 21 条
    #    全部非 200, 截图内 12 条全部 200。截图视觉上是滚动截断的片段, 但结论
    #    不靠「截图完不完整」—— 靠逐条打过。仪器是探针, 截图只是准入的另一半。

    # ── aliyun_a (控制台 4 个有额度, 全部通过探针) ──

    # ── aliyun_b (控制台 2 个有额度, 全部通过探针) ──

    # ── aliyun_c (控制台 4 个有额度, 3 个通过探针) ──
    # ⛔ ("aliyun_c", "deepseek-v4-flash-0731") **不收**: 控制台写着剩 479,703、
    #    到期 10/31, 而探针两种写法(-0731 / 不带日期)都是 403 FreeTierOnly。
    #    控制台与运行时打架时按**单边证据不收**处理 —— 这正是判据要求双证的
    #    场景, 不是「控制台更权威所以加上」。同型号在 a/b 上今天也是 403, 已一并删除。

    # ══ 非 DashScope (无到期日 → _expiry_of 返回 _FAR_FUTURE → 必然排最后) ══
    #
    # tencent: owner 2026-08-13 控制台 14 个服务 ID + 账号级「用完即停」ON。
    #   ⚠️ 我第一次是拿 GET /models 当清单的 —— 它返回 **102** 个, 而控制台只有
    #      14 个。判据: **接口目录 ≠ 账号权益**。这是形态 A 打在我自己的仪器上:
    #      我想量「这个账号免费能用哪些」, 实际量的是「这个接口对外宣称有哪些」。
    #   14 个里 9 个产出正文(len≥8), 5 个(kimi-k3 / glm-5 / glm-5-turbo /
    #   kimi-k2.6 / glm-5v-turbo)在 max_tokens=200 下 content 恒空 —— 推理 token
    #   把预算吃光, 走到生产的 outcome validation(_MIN_TEXT_LEN=8)一样会被判失败。
    # 下面 4 个是**特化 SKU**(hy-mt2=机器翻译, hy-role/hunyuan-role=角色扮演),
    # 只因为它们是目前**仅有**的亚秒级活口才收进白名单。
    # ⛔ 收进白名单 ≠ 放进池: 它们不进任何 _SLOT_POOLS。要进得先跑
    #    llm_capability_rank 拿到契约通过率 —— 「一个模型在 A 槽表现好不构成把它
    #    放进 B 槽的理由」(本文件 _SLOT_POOLS.MAPPER 处的旧判据), 何况这里连 A 槽都没测过。
    # ⛔ ("tencent", "hy3") 删除 08-13: **402 gateway_error**。402 是 Payment
    #    Required —— 在一个「用完即停」的账号上出现付费类状态码, 比 403 更该警觉。

    # ark (火山方舟): owner 2026-08-13 确认账号级「安心体验」= 用完即停不扣费。
    #   ⚠️ 控制台列表给的是**显示名**(Doubao-Seed-2.0-pro), API 要的是**带日期的 id**
    #      (doubao-seed-2-0-pro-260215)。两者之间没有可推导的规则 —— 我按显示名猜了
    #      17 个只中 3 个, 后来 owner 直接从文档页拷来 18 个官方 id 才定下来。
    #      判据: **显示名不是标识符**。下次控制台加模型, 去文档页拿 id, 不要拼。
    #   📌 官方 id 逐条实打的结果: 18 条里**只有 3 条可调**。其中两条的错误码是
    #      `ModelNotOpen`(本账号未开通), 其余 404 的原文是 "does not exist **or you
    #      do not have access to it**" —— 对一个已知有效的 id, 404 = 无权益不是 id 写错。
    # ⛔ 另外两个可调的 ark 模型都**不收**:
    #    doubao-seed-2-0-pro-260215      —— 已在 _ARK_CONTRACT_REJECTED(前人实测:
    #      AOV 计划返 intent=null/confidence=0.3), 且本轮 llm_capability_rank
    #      量到 **45.5s** —— 没有任何槽的契约容得下。
    #    doubao-seed-character-260628    —— 角色扮演 SKU, 0.96s 快但**没跑过契约**。
    #      同日教训: tencent/kimi-k2.7-code-highspeed 也是「探针看着很快很好」,
    #      走生产管线 0/6 全 http400。快 ≠ 能用。
    # ⛔ ("ark", "deepseek-v4-flash-ga-260731") 删除 08-13: **429 TooManyRequests**。

    # zhipu: 2026-10-07 删除(429 配额用尽, 自 09-16 复审起持续), 见文件上方复审段。
}

# ── 2026-08-10 探针复审剔除 ──────────────────────────────────────────────
# 首次对新注册表跑生产探针(2026-08-10, 生产凭证), 发现三条 08-09 当天还
# 实测 OK 的条目 24 小时内变成 403 quota:
#   aliyun_c/qwen3-max-2025-09-23    08-09 OK 1.6s → 08-10 403 quota
#   aliyun_c/qwen3-vl-32b-instruct   08-09 OK 1.0s → 08-10 403 quota
#   aliyun_c/qwen3.7-max             08-09 OK 1.2s → 08-10 403 quota
# 移除只需探针证据(准入才需要控制台余量 ∩ 探针双证 —— 移除永远不会制造计费
# 风险, 只会让路由更保守), 三条已从 _SAFE_MODELS、每个引用它们的 _SLOT_POOLS、
# tests/test_llm_router_registry.py 的冻结表、golden 快照同步剔除。
#
# 连带后果(未回避, 刻意接受): SLOT.VL 只剩 aliyun_c/qwen3-vl-flash-2026-01-22
# 一条, 而它自己也在 08-13 到期 —— 届时 VL 变空链, call_chain 抛
# All providers exhausted for vl。这正是 §9.1 owner 拍板过的轨迹(明确报错
# 优于把图片请求静默丢给文本模型瞎猜), 不补新 VL 候选。

# Thinking-only models (cannot disable thinking → always reason → slow). Confined to
# REASONING slot; NEVER placed in fast slots (CHAT/MAPPER/CHART). Param layer also
# skips enable_thinking=false for these (no-op / unsupported).
_THINKING_ONLY: frozenset = frozenset({
    "glm-5.4",
    "deepseek-r1", "deepseek-r1-0528", "deepseek-r1-distill-qwen-32b",
    "qwen3-235b-a22b-thinking-2507", "qwq-plus", "kimi-k2.7-code", "kimi-k2-thinking",
    # 2026-07-26 live probes on A/B/C: both SKUs reject
    # enable_thinking=false with Algo.InvalidParameter. Keep them out of every
    # slot whose profile disables thinking; quota and protocol compatibility
    # are separate concerns.
    "qwen3.7-max-2026-05-17", "qwen3.7-max-preview",
})

# Minimal hard-coded known-safe fallback set if the registry goes stale (>21d).
# 2026-08-09 重建后是**以 aliyun_a 为主**的最长跑道集合(4 条 aliyun_a + 1 条
# aliyun_b + 2 条 aliyun_c)+ 两条非 DashScope 文本地板(tencent/zhipu 用完即停)。
# 上一版本注释说"aliyun_c 最长跑道"已经不真实 —— 08-09 重审后 aliyun_a 的
# qwen3.7-flash 系列(10/23 到期)比多数 aliyun_c 条目跑道更长, 集合按「跑道最长
# + 当天探针通过」逐条选, 不再是单一账号。
#
# ⚠️ 2026-09-15 (OPS-VL-SLOT-QWEN38-FLASH-20260915) 推翻了下面这条取舍, 原文保留
# 在后面供对照。推翻的理由是**前提没了**: 「业务 7 天仅 1 次真实 VL 调用」——
# 拍照核验(耳标识别 / 肉品外观初评, PR #791)把 VL 变成了一条产品路径,
# Steve 2026-09-15 拍板重新接上。
#
# 🔴 VL 候选**必须**同时进本集合, 而不是只进 `_SAFE_MODELS` —— 这正是下面
#    deepseek 那段用实测记下来的同一个坑:
#      `_REGISTRY_AUDIT_DATE(2026-08-13) + _REGISTRY_MAX_AGE_DAYS(21)`
#      ⇒ **2026-09-04 起 registry 已超龄**, 今天 09-15 就在超龄区间里。
#    2026-09-15 实测(改动前):
#      _refuse_reason("aliyun_c_vl", "qwen3.8-flash") == 'registry_stale'
#    ⇒ 只加 `_SAFE_MODELS` 的话这次改动**上线即无效**, 而它的表现与
#      「模型不可用」完全同形(照样是 VL 无候选 → 500), 没有任何信号能分开两者。
#
# ── 以下为 2026-08-09 的原文(已被上面推翻, 存档) ──
# ⛔ 集合里刻意**不含任何 VL 模型** —— VL 在 staleness 下会**完全变黑**, 这是
# 已知且记录在 plan 里的取舍(业务 7 天仅 1 次真实 VL 调用, 明确报错优于文本模型
# 瞎猜图片, 同 §9.1 对 VL 到期的处置一致), 不是遗漏。Fail SAFE, not open —— 但
# "safe" 不承诺"每个槽都有兜底", 只承诺"有兜底的槽兜底的是活的模型"。
_MINIMAL_SAFE_SET: frozenset = frozenset({
    # 2026-11-12: 新的主力两家(付费)必须在超龄最小集里 —— 否则 registry 一超龄, 全部槽只剩停用账号
    #    与本地兜底, 等于整站 AI 停摆; 与 11-03 把 local_canada 放进来同一个理由。
    ("anthropic", "claude-haiku-5-5"),
    ("anthropic", "claude-sonnet-5-5"),
    ("openai", "gpt-5.4-nano"),
    ("openai", "gpt-5.4-mini"),
    ("openai", "gpt-4.1-mini"),
    ("openai", "gpt-6-luna"),
    # 2026-11-03: 本地兜底在 registry 超龄时也必须保留 —— 它是 aliyun 全部欠费/耗尽时唯一还能答的一跳。
    ("local_canada", "qwen3:8b"),
    *([_LOCAL_27B_PAIR] if _LOCAL_27B_PAIR else []),
    *_ALIYUN_FREE_QUOTA,
    # 2026-10-07: aistore ×3 / deepseek 官方 ×2 / zhipu ×1 随注册表一并删除
    # (复审段见 `_REGISTRY_AUDIT_DATE`)。保留下来的教训(原 deepseek 段, 2026-08-15 实测):
    # 🔴 新候选只加进 `_SAFE_MODELS` 是**不够的** —— registry 一超龄, 不在本集合里的
    #    一律被 `_refuse_reason` 判 "registry_stale"。⛔ 否决过的替代方案:「复审时
    #    bump _REGISTRY_AUDIT_DATE」—— **依赖「有人记得」的兜底不是兜底。**
    #    本集合的存活性由 smartbi/scripts/minimal_safe_set_liveness.py 单独量。
    # 2026-08-13 重建。上一版(08-09 建)的9 个条目今天实测 **6 个已死** ——
    # 包括它自己的三根支柱 qwen3.8-max(三账号各 100 万、到期 11/01)。
    #
    # 🔴 这是同一个陷阱第二次: 08-09 重建时的原话是「旧集合 13 个条目里 8 个
    #    已实测死亡 —— fail-safe 退守的目标本身是死的」。当时的修法是「只收跑道
    #    最长 + 当天探针通过的」—— 而「跑道最长」恰恰是今天全部死掉的那批。
    #    判据: **fail-safe 集合的存活性要和主池一起量, 每轮都要**。它只在
    #    registry 超龄时才被用到, 所以它坏了不会有任何日常信号报出来。
    # (原此处的 zhipu/glm-4.5-air 文本地板 2026-10-07 删除。)
})


def _expiry_of(account: str, model: str) -> datetime.date:
    """Sort key: the (account, model)'s free-grant expiry; _FAR_FUTURE if unknown/None
    (tencent/zhipu). Used to order chains soonest-expiry-first WITHIN a quality tier."""
    exp = _SAFE_MODELS.get((account, model), _QWEN4_35B_PAIRS.get((account, model), _FAR_FUTURE))
    return exp if exp is not None else _FAR_FUTURE


# ═══════════════════════════════════════════════════════════════════════════
# 实测能力表 —— `_build_chain` 的**主**排序键 (owner 2026-08-10 拍板「按能力排」)
#
# 历史模型能力评测脚本已退休；运行时注册链以本模块配置为准。
#   · prompt 同源: 生产自己的 `_build_t3_prompt`
#   · 判据同源: 生产自己的 `_t3_contract_violation` (call_chain 真正用来接受/
#     拒绝一次应答的那个函数), ⛔ 没有手写答案表
#   · 题目同源: 回归电池 CASES 里每条链的首问 + 无上下文依赖的单问, 选法算出来
#
# ⚠️ **这张表能区分什么, 不能区分什么 —— 先读这段再用它下结论。**
#    2026-08-10 首次实测 19 个 REVIEW 候选: **18 个 6/6 满分**。也就是说
#    「契约合格」是一道**地板题**, 不是能力题 —— 它区分不出模型强弱, 只能区分
#    「能不能用」。所以本表实际排出来的是: 达标 → 快 → 快到期先用。
#    ⛔ 不要因为某个模型在这里 6/6 就说它"能力强"; 它只说明它没被链拒绝。
#    要真正区分强弱, 需要一道会让好模型和更好的模型分开的题 —— 现在没有,
#    这是**已知缺口**, 写在这里以免下一个人把满分读成能力证明。
#
# 🔴 那次实测唯一真正被区分出来的事: `aliyun_c/deepseek-v3.2` **0/6 全 403 quota**,
#    而按旧的纯到期日排序它正好是 REVIEW 链的**链头** —— 每次 REVIEW 调用都先
#    在一个已耗尽的模型上撞一跳。这就是"按到期日排"最贵的失败形状: 排序键
#    对"这个模型今天还活着吗"完全沉默。
#
# 值 = (契约通过率, 中位延迟秒)。REVIEW/MAPPER 两槽分别测过, 同一 (账号,模型)
# 跨槽 p50 差 ≤0.1s, 故合成一张表; 未在此表中的条目 = 没测过, 见 `_capability_tier`。
_CAPABILITY_MEASURED_AT = datetime.date(2026, 8, 13)
_CAPABILITY_MAX_AGE_DAYS = 21   # 超龄 → 忽略本表, 退回纯到期日排序(旧行为)
_CAPABILITY_PASS_FLOOR = 0.5

# 2026-08-12 重测(同一脚本、同一 slot、同一 6 道电池真题, 22 个候选全覆盖 ——
# 这次把 _TEXT_TAIL 的地板也测进来了, 上一版只测了池内候选, 于是地板三条一直
# 「没测过」躺在 band 1)。
#
# ⚠️ **这张表能说什么, 不能说什么** —— 达标的 14 个**全是 6/6**。契约仍然是
#    地板题, 它测的是「能不能用」, 不是「谁更会规划」。⛔ 不要因为某条排在前面
#    就说它能力强 —— 排序里真正由本表决定的只有两件事: 达不达标(0.0 沉底) 和
#    落在哪个延迟档。
#
# 🔴 两轮同源读数暴露出一个真信号: **kimi-k2.7-code 是抖的, 不是慢的**。
#    同一晚两轮: aliyun_c 5.8s → 9.2s, aliyun_a 5.8s → 7.8s, 而同轮里
#    qwen3.7-flash-2026-07-15 是 1.7 → 1.5、qwen3.6-plus 是 4.0 → 4.1 (±0.1)。
#    08-10 记的 12.9/16.1/19.2 与今天任一轮都对不上。抖的候选放在链头最坏 ——
#    但**不需要手写黑名单**: 单跳预算 6s 一上它自己落进 band 3 沉底。
#    (owner 2026-08-12: 「别用 kimi k2.7 code」。判据成立, 只是理由是「不稳」
#     而不是「慢」。)
#
# 📌 zhipu/glm-4.5-air 今天 6/6 1.8s, 是地板里最快的 —— 但**不据此把它前移**:
#    它被钉在 _TEXT_TAIL 最后一位是 08-09 一次生产事故的结论(某些槽稳定超时,
#    连累后面 4 个健康候选被熔断)。一次好读数推翻不了那条判据。
_CAPABILITY: Dict[Tuple[str, str], Tuple[float, float]] = {
    # 2026-10-07: aistore ×2 / zhipu ×1 的读数随账号出局一并删除(见 _REGISTRY_AUDIT_DATE)。
    # ── 2026-08-13 重测记录已归档；此处仅保留运行时链配置。
    #    --slot review` + `--slot reasoning`, 生产凭证、生产 prompt、生产判据 ──
    #
    # 🔴 本轮最贵的一条读数: **tencent 的 kimi-k2.7-code 与 -highspeed 都是 0/6
    #    全 http400**。而我自己写的探针给它们的读数是「1.2s / 2.8s, 正文 45-53 字,
    #    完全正常」。差别在于我的探针是**自己拼的 payload**, 没经过生产的
    #    normalize → _apply_slot_params 两步管线。
    #    ⚠️ 这个坑本文件 08-12 那段注释里已经写过一模一样的一次(「我第一版自己拼
    #       payload 的探针漏了 _apply_slot_params, 把 tencent/deepseek-v4-flash-202605
    #       误判成 empty」)。**写在注释里的教训没能拦住下一个人**, 所以再写一遍判据:
    #       ⛔ **判断一个候选能不能用, 只认走生产管线的探针。** 手拼 payload 的读数
    #          既会造假阴性(把好的判死), 也会造假阳性(把 400 的判活) —— 后者更贵,
    #          因为它会被排进链头。
    ("tencent", "deepseek-v4-flash-202605"): (1.0, 1.9),
    ("ark", "doubao-seed-2-0-code-preview-260215"): (1.0, 4.4),
    ("aliyun_a", "qwen3.7-max-2026-05-17"): (1.0, 7.3),
    ("aliyun_a", "qwen3.7-max-preview"): (1.0, 8.7),
    ("aliyun_a", "kimi-k2.7-code"): (1.0, 10.3),
    ("tencent", "mimo-v2.5-pro"): (1.0, 24.7),
    ("ark", "doubao-seed-2-0-pro-260215"): (1.0, 45.5),
    # ── 0/6 全 http400 —— 不是慢, 是生产管线直接被拒。达标线 0.5 之下 → 沉底 ──
    ("tencent", "kimi-k2.7-code-highspeed"): (0.0, 0.5),
    ("tencent", "kimi-k2.7-code"): (0.0, 0.5),
    # ── 08-12 读数, 本轮**未重测** ──────────────────────────────────────────
    # 排名脚本只跑 `_SLOT_POOLS` 里的候选, 不跑 `_TEXT_TAIL` 的地板。这两条是地板,
    # 所以它们的数还是 08-12 的。📌 这本身是个缺口: 地板恰恰是「前面全挂时唯一
    # 还能答的那个」, 它的读数却是最少被刷新的。08-13 已经实测到两条地板
    # (ark/deepseek-v4-flash-ga-260731 与 tencent/hy3)在 24 小时内死亡。
    ("tencent", "minimax-m2.7"): (1.0, 15.0),
}


# ═══════════════════════════════════════════════════════════════════════════
# 计划合法性 —— 「按能力排」真正用得上的那把尺子 (2026-08-10 实测)
#
# 值 = 在 7 道真实电池问句上, 模型**编造提示词里没有的枚举值**的处数。
# schema 由运行时注册链直接提供。
#       (合法值从 `_build_t3_prompt` 现解析, ⛔ 不在任何地方另写一份枚举)
#
# 🔑 为什么是这把尺子, 前两把为什么不行:
#   · 契约合格率: 19 个候选 18 个满分 —— 地板题。照它排序会退化成纯延迟升序,
#     实测把电池从 83 打到 61(见 _build_chain docstring 里的自我推翻)。
#   · 与参照模型比对: 参照自己会因额度烧完而死, 死了就全 0。
#   本表判的不是「答得对不对」(那要人猜标准答案), 而是「有没有编说明书里没有的
#   值」—— 客观, 且直接对应下游失败: 确定性代码只认枚举内的值。
#
# 🔴 端到端佐证: `qwen3.5-plus` 在「下周需要多少兼职」上编 `named="next_week"`;
#    它当链头的三轮电池里 [51] **三轮全挂**, 而 glm-4.6 当链头的三轮**一次没挂**。
#
# ⚠️ 单样本噪声: 同一模型在不同账号上打分不完全一致(qwen3.7-max-2026-05-17
#    在 a 上 1 处、b/c 上 0 处)。**别把它当精确排名** —— 它只可靠区分
#    「稳定零越界」与「会编枚举」两档, 所以下面的 `_plan_schema_tier` 也只分档。
_PLAN_SCHEMA_MEASURED_AT = datetime.date(2026, 8, 10)
_PLAN_SCHEMA_VIOLATIONS: Dict[Tuple[str, str], int] = {
    # 2026-10-07: aistore ×2 的读数随账号出局一并删除(见 _REGISTRY_AUDIT_DATE)。
    ("aliyun_a", "qwen3.8-max"): 0,
    ("aliyun_a", "kimi-k2.7-code"): 0,
    ("aliyun_a", "deepseek-v4-flash-0731"): 1,   # 编 "tomorrow"
    ("aliyun_a", "qwen3.7-max-2026-05-17"): 1,   # 编 "next_week"
}


# 单跳延迟预算 + 延迟档 —— **粗档参与排序, 不作连续键**。
#
# 🔴 连续键 vs 粗档, 这个区别就是 2026-08-10 那次回归的全部内容: 把中位延迟当
#    **连续键**, 在「上一位全平手」时会退化成「最小最快的模型排最前」(实测把
#    回归电池从 83 打到 61)。粗档不会 —— 1.7s / 2.7s / 2.8s 同属一档, 它们之间
#    仍由到期日决定先后, 只有跨档(2.8s vs 19.2s)才重排。
#
# ⚠️ owner 2026-08-10 拍板把预算从 10s 放宽到 25s: 实测零越界的 kimi-k2.7-code
#    (12.9~19.2s)本来被 10s 上界整个挡在外面, 而**能答对但慢**好过**答不出来**。
#    定 20s 而不是更大: 总预算必须放得下两次满额尝试(见 test_semantic_planner_budget
#    的 test_total_budget_leaves_room_for_a_second_attempt), 20×2=40 ≤ 45 总预算,
#    而 45 又在 nginx 默认 60s 之下留了 15s 余量。⚠️ kimi-k2.7-code 在 aliyun_c 上
#    实测 19.2s, 正好卡在这条线上 —— 它是「勉强够得着」而不是「宽裕」。
#    放宽前逐层核对过上游没有更短的闸: Java `RestaurantAgentRuntimeClient`
#    是 `readTimeout(0)`(不限), 前端 75~180s, nginx 默认 60s —— Python 这 25s
#    原本就是瓶颈, 放到 25/45 仍在 nginx 之下。
#
# ⛔ 但放宽**不等于**让慢模型往前排: 一个 19.2s 的模型排在 2.8s 的前面, 只会让
#    降级路径上的用户多等 16 秒。所以 `_latency_band` 把「快」单独分一档。
# 2026-08-12: 20.0 → 6.0。上面那段把 20 的理由写成「kimi-k2.7-code 实测 19.2s,
# 正好卡在这条线上」—— 也就是**整条链的预算是被一个候选撑起来的**。当天重测:
# kimi 在 c/a 上是 5.8s、b 上 10.2s(08-10 记的 12.9/16.1/19.2 已过期), 而池子里
# 现在有 1.7s / 1.8s / 1.8s 的 6/6 候选。为了等一个抖到 20s 的候选让所有人等 45s,
# 这笔账不成立。
# ⛔ 这个数同时是 `_latency_band` 的 2/3 分界(实测可接受 vs 实测必然超时), 所以
#    砍它会连带改链顺序 —— 改完必须看 golden 快照的 diff, 那正是上一次发现
#    「新加的快模型被排到链尾」的方式。
_SLOT_HOP_BUDGET_SECONDS = 6.0     # 单跳预算; restaurant_intent 直接 import 它,
                                   # 不另写一份(两份必漂, 漂了就是「排序按 A 算、
                                   # 真超时按 B 算」)
_FAST_LATENCY_SECONDS = 5.0        # 「快」档门槛


def _latency_band(account: str, model: str) -> int:
    """0 = 实测快(≤5s), 1 = 没测过, 2 = 实测可接受(≤单跳预算), 3 = 实测必然超时。

    「没测过」照例排在「实测好」与「实测差」之间 —— 缺席不构成任何一侧的证据。
    """
    measured = _CAPABILITY.get((account, model))
    if measured is None:
        return 1
    p50 = measured[1]
    if p50 <= _FAST_LATENCY_SECONDS:
        return 0
    return 2 if p50 <= _SLOT_HOP_BUDGET_SECONDS else 3


def _plan_schema_tier(account: str, model: str) -> int:
    """0 = 实测零越界, 1 = **没测过**, 2 = 实测有越界。

    与 `_capability_tier` 同一条纪律: 没测过的既不提前也不沉底 —— 它没有证据
    支持任何一边, 把「缺席」折叠进任何一侧都是拿沉默当证据。
    """
    got = _PLAN_SCHEMA_VIOLATIONS.get((account, model))
    if got is None:
        return 1
    return 0 if got == 0 else 2


def _capability_stale(today: Optional[datetime.date] = None) -> bool:
    """能力表超龄 → 排序退回纯到期日(旧行为), 而不是拿一份陈旧读数硬排。"""
    today = today or _today()
    return (today - _CAPABILITY_MEASURED_AT).days > _CAPABILITY_MAX_AGE_DAYS


def _capability_tier(account: str, model: str) -> int:
    """0 = 实测达标, 1 = **没测过**, 2 = 实测不达标。

    没测过的排在达标之后、不达标之前 —— 它既没有证据支持提前, 也没有证据
    支持沉底。⛔ 不要把"没测过"折叠进任何一边: 那正是"缺席的证据被当成证据"
    (memory: feedback_omission_disguises_ambiguity_as_certainty)。
    """
    measured = _CAPABILITY.get((account, model))
    if measured is None:
        return 1
    return 0 if measured[0] >= _CAPABILITY_PASS_FLOOR else 2


# ⛔ 这里**刻意没有** `_capability_latency()` 排序键。第一版有, 它把链头从
#    glm-4.6 换成了 qwen3-next-80b(更快更小), 回归电池同版本两轮逐条相同的
#    61/85(改动前 80/85)。理由见 `_build_chain` docstring 里那段自我推翻:
#    契约是地板题, 18/19 满分并列 → 排序退化成纯延迟升序 = 最小最快的排最前。
#    延迟是**约束**不是**能力代理**; `_CAPABILITY` 里仍然存着 p50, 但它只用来
#    给人看(llm_capability_rank 的报表会标出超预算的候选), 不参与排序。


def _today() -> datetime.date:
    """可注入时钟缝: 生产 = 真实今天; 测试 monkeypatch 此函数冻结日期,
    避免 call_chain 类测试随真实日期漂移碎裂 (2026-07-23 修)。"""
    return datetime.date.today()


def _registry_stale(today: Optional[datetime.date] = None) -> bool:
    """Staleness fail-safe: registry older than _REGISTRY_MAX_AGE_DAYS → caller WARNs
    and narrows to _MINIMAL_SAFE_SET (fail safe). Toggle states drift in console."""
    today = today or _today()
    return (today - _REGISTRY_AUDIT_DATE).days > _REGISTRY_MAX_AGE_DAYS


def _refuse_reason(account: str, model: str,
                   today: Optional[datetime.date] = None, *, workspace: bool = False,
                   fallback_slot: Optional[str] = None) -> Optional[str]:
    """SINGLE billing-safety gate — called from BOTH call_chain and call_chain_stream
    (streaming historically lacked the expiry gate — this unifies them). Returns a
    reason string to REFUSE (skip to next chain entry), or None to allow.

    Order: allowlist membership (the safety invariant) → paid-name denylist veto →
    call-time expiry hard-drop. The expiry drop MUST happen here, not just via sort:
    an ascending-expiry sort puts the most-expired model at the HEAD (tried first) —
    refusing at call time is the actual billing guard (billing-audit CRITICAL 1)."""
    if account == _AURORA_ACCOUNT:
        if (not fallback_slot or not _requires_27b(SLOT(fallback_slot))
                or _aurora_quiet_hours() or _account_disabled(account)):
            return "provider_disabled"
        return None if (account, model) == _aurora_pair() else "not_allowlisted"
    if account == _AURORA_CHART_PAIR[0]:
        if (account, model) != _AURORA_CHART_PAIR:
            return "not_allowlisted"
        return "provider_disabled" if _account_disabled(account) else None
    pair = (account, model)
    text_fallback = _is_qwen4_text_fallback(fallback_slot, pair)
    disabled = _account_disabled(account, "decision" if workspace else fallback_slot)
    if model == "glm-5.4":
        if fallback_slot != "decision" or _CHOICE_PAIR.get() != pair or not glm_choice_enabled():
            return "choice_only"
        from common.stage_decision import requested, enabled
        if requested() and (not enabled() or pair != ("aliyun_c_vl", "glm-5.4")):
            return "stage_decision_refused"
        disabled = account in _DISABLED_ACCOUNTS
    if account.startswith("aliyun"):
        if disabled:
            return "provider_disabled"
        if is_paid_denied(model):
            return "paid_denylist"
        policy = DECISION_ALIYUN_ALLOWLIST.get(account, {}).get(model)
        if policy is None and pair in _QWEN4_35B_PAIRS:
            action_allowed = _ACTION_LOGPROB_CONTEXT.get() and (
                account not in _B_ACCOUNT_NAMES or os.getenv("LLM_ACTION_POOL_B_QWEN4", "0") == "1"
            )
            if text_fallback or action_allowed:
                policy = ("compatible", _QWEN4_35B_PAIRS[pair])
        if policy is None:
            return "not_allowlisted"
        if policy[0] == "workspace":
            return None if workspace else "native_only"
        if workspace:
            return "not_workspace"
    today = today or _today()
    # Scoped text grants are explicitly registered through their own expiration date.
    if _registry_stale(today) and pair not in _MINIMAL_SAFE_SET and not text_fallback:
        return "registry_stale"          # fail SAFE: only minimal set until re-audit
    if pair not in _SAFE_MODELS and pair not in _QWEN4_35B_PAIRS:
        return "not_allowlisted"         # not a confirmed-ON model on this account
    if disabled:
        return "provider_disabled"       # 停用账号(见 `_DISABLED_ACCOUNTS`), 不发请求
    if is_paid_denied(model):
        return "paid_denylist"           # final veto: 禁用型号(含前缀): qwen-max 系列 / qwen3.8-flash / qwen3.7-flash
    exp = _SAFE_MODELS.get(pair, _QWEN4_35B_PAIRS.get(pair))
    if exp is not None and today >= exp:
        return "expired"                 # free grant lapsed → may bill → hard-drop
    return None


def _slot_refuse_reason(slot: "SLOT", account: str, model: str, *args: datetime.date) -> Optional[str]:
    if account == _AURORA_ACCOUNT or slot is SLOT.DECISION or (account, model) in _QWEN4_35B_PAIRS:
        return _refuse_reason(account, model, *args, fallback_slot=slot.value)
    return _refuse_reason(account, model, *args)


class DirectCallRefused(RuntimeError):
    """不经路由器、自己直连阿里云的调用, 型号或账号不在允许范围 ⇒ 不发请求。"""


ALIYUN_DISABLED_MESSAGE = "图片识别暂不可用：已停用云端模型，本地没有可用的视觉模型"


class AliyunDisabledError(DirectCallRefused):
    def __init__(self, message: str):
        self.user_message = failure_text("vision") if message == ALIYUN_DISABLED_MESSAGE else message
        super().__init__(f"{self.user_message} (provider_disabled)")


def require_aliyun(message: str = ALIYUN_DISABLED_MESSAGE) -> None:
    if not aliyun_enabled():
        raise AliyunDisabledError(message)


def direct_call_refusal(api_key: str, model: str, base_url: str) -> Optional[str]:
    """Only send to the configured HTTPS endpoint for the identified Aliyun account."""
    if not aliyun_enabled():
        return "provider_disabled"
    key = (api_key or "").strip()
    if not key:
        return "empty_api_key"
    matches = []
    for account in DECISION_ALIYUN_ALLOWLIST:
        configured_url, configured_key = _provider_config(account)
        if key == configured_key.strip():
            matches.append((account, configured_url))
    if not matches:
        return "unknown_api_key"
    if len(matches) != 1:
        return "ambiguous_api_key"
    account, configured_url = matches[0]
    url = str(base_url or "").rstrip("/")
    if not url or url != configured_url.rstrip("/"):
        return "base_url_mismatch"
    try:
        endpoint = urlsplit(url)
        if (endpoint.scheme != "https" or not endpoint.hostname or endpoint.username is not None
                or "?" in url or "#" in url):
            return "base_url_mismatch"
    except ValueError:
        return "base_url_mismatch"
    if (account, model) not in _SAFE_MODELS:
        return "not_allowlisted"
    return _refuse_reason(account, model)


def require_direct_call_allowed(api_key: str, model: str, base_url: str) -> None:
    """不允许就抛 DirectCallRefused。调用方必须放在发送前, 且不要放进会吞异常的 try 里。"""
    require_aliyun()
    reason = direct_call_refusal(api_key, model, base_url)
    if reason is not None:
        logger.warning("Aliyun direct call refused: %s", reason)
        raise DirectCallRefused(f"模型请求已拒绝: {reason} (只允许阿里云白名单内还有免费额度的模型)")


def _configured_candidate_refusal(slot: "SLOT", account: str, model: str) -> Optional[str]:
    # The paid-generative gate applies to EVERY slot, decision included (c4 review P1:
    # an early return for SLOT.DECISION let a DB-configured decision chain send to
    # openai/anthropic without LLM_PAID_GENERATIVE). Only the aliyun *_unverified
    # pool check below is slot-specific.
    # The default builder applies the paid-generative gate when it constructs
    # SLOT_MODELS. A database-supplied list must pass the same gate.
    if account in _PAID_ACCOUNTS and not _paid_generative_enabled(account):
        return "paid_generative_disabled"
    if slot in (SLOT.CHAT, SLOT.EXTRACTION) and account.startswith("aliyun"):
        if (account, model) not in _SLOT_POOLS[slot]:
            return f"{slot.value}_unverified"
    return None


def _log_cache_and_record_budget(slot_value: str, account: str, model: str, body: Dict[str, Any]) -> None:
    """Parse usage from a successful response: log cache-hit ratio **and record
    month-to-date DeepSeek spend**. Mirrors the streaming path's [cache] log
    line so observability is uniform across both paths.

    ⚠️ 2026-08-15 之前这个名字是**在说谎**: 它叫 `..._and_record_budget`, 而
    函数体里只有 log —— `llm_budget.record_local` 一个生产调用点都没有。
    docstring 当时是诚实的(只说 log), 于是**只有名字是假的**, 而名字正是下一个
    人最先读到的东西。现在记账接上了, 名字才变真。
    ⇒ 判据: 名字与函数体不一致时, **改哪一个都行, 但不许留着**。

    DashScope emits `prompt_tokens_details.cached_tokens`; we read it
    defensively along with the legacy `prompt_cache_hit_tokens` field that
    older providers used.
    """
    try:
        usage = (body or {}).get("usage") or {}
        prompt_total = int(usage.get("prompt_tokens") or 0)
        completion = int(usage.get("completion_tokens") or 0)
        details = usage.get("prompt_tokens_details") or {}
        cached = int(
            details.get("cached_tokens")
            or usage.get("prompt_cache_hit_tokens")
            or 0
        )
        if prompt_total > 0:
            pct = 100 * cached // prompt_total if cached else 0
            logger.info(
                f"[cache] slot={slot_value} via {account}/{model}: "
                f"prompt={prompt_total} cached={cached} ({pct}%) completion={completion}"
            )
        # ── 记账(2026-08-15 接上) ──────────────────────────────────────
        # 🔴 在此之前, 这个函数的**名字**写着 record_budget, 而函数体里只有 log:
        #    `common/llm_budget.record_local` 与 `deepseek_over_budget` **零生产
        #    调用点**, 整个模块是死代码 —— 而它正是 $19.49/12 天那次事故之后建的。
        #    上面已经把三个 token 数解析出来了, 记账只差这一行。
        #
        # ⛔ 只接 `record_local`(纯观测, 零行为改变), **不接 `deepseek_over_budget`**
        #    (它会**拒绝调用**): 9-13 之后 deepseek 是五个槽的主力, 拒绝它 =
        #    五个槽全黑。将来要做也必须是**告警而不是拒绝**, 或者带一个
        #    「它是唯一活着的候选时永不拒绝」的逃生门。单独立项。
        #
        # ⚠️ `record_local` 内部只对 DeepSeek 计价(别的模型返回 0), 所以这里
        #    无条件调用是安全的, ⛔ 不要在这里再写一遍「是不是 deepseek」的判断
        #    —— 那就是第二份价格知识(形态 D)。
        record_local(model, prompt_total, completion, cached)
    except Exception as e:
        logger.debug(f"[cache] parse failed (non-fatal): {e}")


# ─── Per-account circuit breaker (J1 — Apr 24 2026) ───
# When aliyun_b/glm-5 rate-limits, every chart-recommend used to pay the full
# cascade (~28s observed in prod). After CB_THRESHOLD consecutive failures of
# a provider, skip it for CB_COOLDOWN seconds. Resets on first success or
# after cooldown expires.
_CB_FAILURES: Dict[str, int] = {}        # provider name → consecutive failure count
_CB_LAST_FAIL: Dict[str, float] = {}     # provider name → unix ts of last failure
_CB_LOCK = Lock()

CB_THRESHOLD = 2      # consecutive failures before skip kicks in (Apr 28 was 3)
CB_COOLDOWN = 60.0    # seconds to skip after threshold reached


def _cb_limits(provider: str) -> Tuple[int, float]:
    account, _, model = provider.partition("/")
    if account == _AURORA_ACCOUNT or (account, model.split("/", 1)[0]) == _LOCAL_27B_PAIR:
        return 3, 30.0
    return CB_THRESHOLD, CB_COOLDOWN


def _cb_should_skip(provider: str) -> bool:
    """Return True if the provider is currently in cooldown.

    Auto-resets the failure counter when cooldown elapses so the provider
    gets one re-probe attempt; if that probe fails the counter starts again.
    """
    with _CB_LOCK:
        fails = _CB_FAILURES.get(provider, 0)
        threshold, cooldown = _cb_limits(provider)
        if fails < threshold:
            return False
        last = _CB_LAST_FAIL.get(provider, 0.0)
        if (time.time() - last) < cooldown:
            return True
        # Cooldown elapsed — reset and allow a re-probe
        _CB_FAILURES[provider] = 0
        return False


def _cb_is_open_readonly(provider: str) -> bool:
    """`_cb_should_skip` 的**只读**版本：判断但不重置计数器。

    ⚠️ 为什么不能直接用 `_cb_should_skip`：它在冷却期满时会把失败计数清零，
    等于**消耗掉「再探一次」的额度**。可用性预检每次问答都要跑一遍，用带副作用的
    函数会让真正的调用失去那次重试机会 —— 预检本身不该改变系统行为。
    """
    with _CB_LOCK:
        fails = _CB_FAILURES.get(provider, 0)
        threshold, cooldown = _cb_limits(provider)
        if fails < threshold:
            return False
        return (time.time() - _CB_LAST_FAIL.get(provider, 0.0)) < cooldown


def slot_has_usable_provider(slot: "SLOT") -> bool:
    """该 slot 的降级链上还有没有一档现在能用。**只读，不改任何状态。**

    🔴 存在的理由（Steve 2026-08-07 拍板）：配额耗尽时要**整体封闭 AI 入口**，
    不许降级到非 LLM 能力。而确定性层（晋升表 / 缺口判定 / 域外拒答）压根不调
    LLM，它们会在链已经死透时照样产出答案 —— **部分可用比完全不可用更危险**，
    因为用户无法判断此刻这个答案的可信度。所以必须在**入口处**事前判定。

    ⛔ 判据只读现有状态（allowlist / 过期 / 熔断 / 有没有 key），不新增任何
    「猜它还行不行」的逻辑 —— 那会变成第二处可用性定义。
    """
    today = _today()
    chain = SLOT_MODELS.get(slot, ())
    if not chain:
        # 🔴 2026-10-07: 链本身是空的 = **一个通道都没有**, ⛔ 不是「没配 key」。
        #    下面那条 `configured == 0 → True` 的豁免是给「测试环境不配 key」用的;
        #    空链原来也会落进它(configured 恒为 0)而被报成「可用」—— 一个结构上
        #    无后备的槽在入口预检里显示为健康。清掉 aistore/deepseek/zhipu 之后
        #    「没有后备」是真实可能的状态, 必须明确报出来。
        return False
    configured = 0
    for account, model in chain:
        _base_url, api_key = _provider_config(account)
        if not api_key:
            continue
        configured += 1
        if _slot_refuse_reason(slot, account, model, today) is not None:
            continue
        if _cb_is_open_readonly(f"{account}/{model}"):
            continue
        return True
    # ⛔ 一个 key 都没配 = **配置问题**, 不是运行期额度耗尽 —— 这道闸不判它。
    #    第一版把两者混为一谈: 测试环境本来就不配 key(LLM 在更上层被 mock),
    #    结果整套餐饮问答被封闭, **全仓新增 54 个失败**。
    #    判据: 这道闸的职责是「链路跑着跑着用完了」, 不是「有没有装好」。
    #    真的漏配 key 时, router 在被调用时照旧抛 exhausted, 那条路仍然安全。
    return configured == 0


def _cb_record_failure(provider: str) -> None:
    """Increment failure counter and stamp the failure time."""
    with _CB_LOCK:
        _CB_FAILURES[provider] = _CB_FAILURES.get(provider, 0) + 1
        _CB_LAST_FAIL[provider] = time.time()


def _cb_record_success(provider: str) -> None:
    """Reset failure counter on a clean success."""
    with _CB_LOCK:
        if _CB_FAILURES.get(provider):
            _CB_FAILURES[provider] = 0


def get_cb_stats() -> Dict[str, Any]:
    """Snapshot of circuit-breaker state for ops visibility."""
    with _CB_LOCK:
        now = time.time()
        skip_now = [
            p for p, n in _CB_FAILURES.items()
            if n >= _cb_limits(p)[0] and (now - _CB_LAST_FAIL.get(p, 0.0)) < _cb_limits(p)[1]
        ]
        return {
            "failures": dict(_CB_FAILURES),
            "last_fail": dict(_CB_LAST_FAIL),
            "skip_now": skip_now,
            "threshold": CB_THRESHOLD,
            "cooldown_seconds": CB_COOLDOWN,
            "local_27b": {"threshold": 3, "cooldown_seconds": 30.0},
        }


# ─── Quota-exhaustion skip cache (2026-06-22) ───
# The circuit breaker above re-probes every CB_COOLDOWN (60s). That cadence is
# correct for *transient* failures (timeout / 5xx) but wrong for free-tier
# *quota* exhaustion, which lasts until the account's MONTHLY reset. Re-probing
# an exhausted model every 60s just burns a 403 round-trip on every request
# (egress audit 2026-06-22: qwen3.7-max-2026-06-08 on aliyun_b = 409 calls/7d,
# 0 success, all 403 FreeTierOnly — pure spin before falling to a working SKU).
#
# So when a model returns a *quota* signal (403 FreeTierOnly / 429 / 402, i.e.
# _is_quota_exhausted is True), skip that (account,model) for QUOTA_SKIP_TTL —
# long enough to stop the per-request spin, short enough to re-probe a few times
# a day and pick up the monthly free-quota reset. This is layered ON TOP of the
# circuit breaker (both checked before a call); a clean success clears both.
#
# Quality is preserved: premium SKUs (qwen3.7-max for INSIGHTS/REVIEW) still sit
# at the chain head and are tried first after each TTL re-probe / monthly reset —
# they're only skipped while *known* exhausted, not demoted out of the chain.
_QUOTA_EXHAUSTED_UNTIL: Dict[str, float] = {}   # "account/model" → unix ts to skip until
_QUOTA_STRIKES: Dict[str, int] = {}             # "account/model" → 连续撞到次数
_QUOTA_LOCK = Lock()
QUOTA_SKIP_TTL = 6 * 3600.0        # 6h: re-probe ~4×/day to catch monthly free-quota reset
QUOTA_SKIP_TTL_MAX = 24 * 3600.0   # 退避上限 —— 每天仍至少试探一次, 接得住月度重置

# ─── Re-probe 节流 (2026-08-06 prod incident: chain total_timeout) ───────────
# 症状: 餐饮审计连续两轮 19/22, 报错是 `All providers exhausted ... chain:
# total_timeout` 而**不是**「没有候选」。实测当时 CHAT/CHART 链里 19 个候选有 5 个
# 是活的 —— 但第一个活的排在第 15 位。
#
# 根因: 一次失败请求会把沿途所有 quota-exhausted 的候选在**同一瞬间**打上标记,
# 于是它们的 TTL 也**同时到期**。下一个请求进来, `_quota_should_skip` 逐个「放行
# 一次 re-probe」, 一口气把 14 个死模型全部真探一遍 —— 每个都是真实 HTTP, 链的
# 总预算(12s)在够到第 15 位那个活模型之前就烧光了。然后它们又被重新标记 6h,
# 6h 后再来一遍 = 稳定复现的死循环。
#
# 修法: re-probe 是**全局限速**的, 不是每个 key 各自到期就放行。窗口到期后仍要
# 抢到这个全局槽位才能真探; 抢不到就顺延一小段, **strikes 不变**(退避语义不受
# 影响, 它衡量的是「这个模型连续几次确认没额度」, 与节流无关)。
#
# 为什么不改链的顺序: `SLOT_MODELS` 的顺序编码的是质量档次, 按「谁最近能用」重排
# 会把弱模型顶到链头。被 skip 的候选本来就是**零成本**跳过(命中即 continue, 不发
# HTTP), 所以死条目留在链头并不费预算 —— 真正费预算的只有这里的踩踏。
QUOTA_REPROBE_MIN_GAP = 30.0       # 全进程两次 re-probe 之间的最小间隔(秒)
_QUOTA_LAST_REPROBE_AT: float = 0.0

# 2026-08-01: 上面那套 6h TTL 只活在**单个进程的内存**里, 于是 prod 日志
# (07-25~08-01, 7 天) 显示:
#     真发请求撞到的 403 : 608 次 ≈ 87/天
#     记忆命中的跳过     : 8283 次 (0 成本 —— 缓存本身是有效的)
#     成功               : 5496 次
# 单个模型 aliyun_c/qwen3.7-max 被撞 70 次 = 10 次/天, 而 6h TTL 的设计预期是
# 4 次/天。多出来的约 60% 来自**每次部署重启清零** + **每个独立进程各撞一遍**
# (每日审计脚本 / eval / 一次性探针都从空白开始)。
#
# 代价不是钱(403 不计费), 是**延迟**: 重启后第一批请求要串行吃掉 7 个 403 往返,
# 而餐饮 T3 整条链的预算只有 _SEMANTIC_TOTAL_TIMEOUT_SECONDS = 12s —— 撞掉的
# 预算会让后面的好模型够不到, 表现为答案掉到更差的兜底档而不是"慢一点"。
#
# 两条改动:
#   1. 把这份记忆落到磁盘, 启动时载入 → 重启和跨进程不再重新发现;
#   2. 连续撞到就把窗口翻倍 (6h → 12h → 24h 封顶), 成功即归零。
#
# ⛔ 刻意**不做永久拉黑**: 免费额度是**月度重置**的, 上面 435-449 行的整段设计
# 就是为了接住那次重置。永久拉黑 = 额度回来了模型也永远不再启用, 而清除它的
# 唯一途径变成重启 —— 那正是我们刚刚在消除的东西。
#
# ⛔ 状态文件**不能**落在 backend/python 里: 部署用
# `rsync -az --delete-after`(deploy-smartbi-python.sh:304) 同步这棵树, 而
# exclude 列表里没有它 —— 每次部署都会把它删掉, 持久化白做。
# 也刻意**不**去 rsync 那边加一条 exclude: 那会让「文件放哪」由两处代码共同决定,
# 改了这里而忘了那里就静默失效。放到代码树之外, 单一真值。
# 落 tempdir: 跨进程共享 + 跨重启存活 + 不进任何同步/构建产物; 重启机器被清掉也
# 只是退回今天的行为(重新发现一次), 不会更糟。
_QUOTA_STATE_PATH = os.environ.get(
    "LLM_QUOTA_STATE_PATH",
    os.path.join(tempfile.gettempdir(), "cretas-llm-quota-state.json"),
)


def _quota_skip_seconds_for(cb_key: str) -> float:
    """当前这一次该跳过多久 —— 按连续撞到次数退避, 封顶 QUOTA_SKIP_TTL_MAX。"""
    strikes = max(1, _QUOTA_STRIKES.get(cb_key, 1))
    return min(QUOTA_SKIP_TTL * (2 ** (strikes - 1)), QUOTA_SKIP_TTL_MAX)


def _quota_save_state() -> None:
    """原子落盘。⚠️ 在调用主路径上 —— 任何异常都必须吞掉, 降级成纯内存行为。"""
    try:
        payload = {
            "version": 1,
            "entries": {
                k: {"until": v, "strikes": _QUOTA_STRIKES.get(k, 1)}
                for k, v in _QUOTA_EXHAUSTED_UNTIL.items()
            },
        }
        tmp = f"{_QUOTA_STATE_PATH}.tmp{os.getpid()}"
        try:
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(payload, fh)
            os.replace(tmp, _QUOTA_STATE_PATH)  # 原子: 并发进程最多互相覆盖, 不会读到半个文件
        except Exception:  # noqa: BLE001
            # os.replace 失败时 tmp 会残留, 每次失败每个 pid 留一个 —— 变异检验
            # (把 os.replace 改成 no-op) 时在工作区里真的看到了残留文件。清掉。
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise
    except Exception:  # noqa: BLE001 — 持久化失败绝不能拖垮路由
        pass


def _quota_load_state() -> None:
    """启动时载入。取磁盘与内存里**更晚**的那个 until, 避免并发进程互相回退。"""
    try:
        with open(_QUOTA_STATE_PATH, encoding="utf-8") as fh:
            payload = json.load(fh)
        now = time.time()
        for key, rec in (payload.get("entries") or {}).items():
            until = float(rec.get("until") or 0.0)
            if until <= now:
                continue                       # 过期的不载入, 让它自然获得一次 re-probe
            if until > _QUOTA_EXHAUSTED_UNTIL.get(key, 0.0):
                _QUOTA_EXHAUSTED_UNTIL[key] = until
                _QUOTA_STRIKES[key] = int(rec.get("strikes") or 1)
    except FileNotFoundError:
        pass
    except Exception:  # noqa: BLE001 — 文件损坏/权限问题都只降级, 不抛
        pass


def quota_marked_for_account(account: str) -> bool:
    """Read whether any model for this account has an unexpired quota mark."""
    with _QUOTA_LOCK:
        now = time.time()
        return any(key.startswith(f"{account}/") and until > now
                   for key, until in _QUOTA_EXHAUSTED_UNTIL.items())


def quota_marked_for_model(account: str, model: str) -> bool:
    """Read the unexpired quota mark for the exact circuit-breaker key."""
    with _QUOTA_LOCK:
        return _QUOTA_EXHAUSTED_UNTIL.get(f"{account}/{model}", 0.0) > time.time()


def _quota_should_skip(cb_key: str) -> bool:
    """True if this (account,model) returned a quota signal within its skip window.

    Auto-clears the mark once the window elapses so the model gets one re-probe; if
    that probe is still quota-exhausted it is re-marked for a **longer** window.
    """
    with _QUOTA_LOCK:
        until = _QUOTA_EXHAUSTED_UNTIL.get(cb_key, 0.0)
        if until <= 0.0:
            return False
        now = time.time()
        if now < until:
            return True
        # 窗口到期 — 但 re-probe 是全局限速的。一次失败请求会把沿途所有耗尽候选
        # 在同一瞬间打标, 它们的 TTL 于是同时到期; 若在这里逐个放行, 单个请求就会
        # 把十几个死模型全部真探一遍并烧光链预算(见 QUOTA_REPROBE_MIN_GAP 处的
        # 事故记录)。抢不到全局槽位的顺延一小段再试。
        global _QUOTA_LAST_REPROBE_AT
        if now - _QUOTA_LAST_REPROBE_AT < QUOTA_REPROBE_MIN_GAP:
            # 顺延, 且**不动 strikes** —— 这不是「又确认了一次没额度」, 只是没排上队。
            _QUOTA_EXHAUSTED_UNTIL[cb_key] = now + QUOTA_REPROBE_MIN_GAP
            return True
        _QUOTA_LAST_REPROBE_AT = now
        # 清掉标记放行一次 re-probe。strikes 保留: 若这次探针仍然 403,
        # 说明它确实还没恢复, 下一个窗口应该更长而不是退回 6h。
        del _QUOTA_EXHAUSTED_UNTIL[cb_key]
        return False


def _quota_record_exhausted(cb_key: str) -> None:
    """Mark this (account,model) as quota-exhausted, with escalating backoff."""
    with _QUOTA_LOCK:
        _QUOTA_STRIKES[cb_key] = _QUOTA_STRIKES.get(cb_key, 0) + 1
        _QUOTA_EXHAUSTED_UNTIL[cb_key] = time.time() + _quota_skip_seconds_for(cb_key)
        _quota_save_state()


def _quota_record_success(cb_key: str) -> None:
    """Clear the quota-exhausted mark on a clean success (quota came back).

    连 strikes 一起清零 —— 额度回来了就该立刻回到最短窗口, 否则一次抖动会把一个
    好模型长期压在 24h 退避里。
    """
    with _QUOTA_LOCK:
        had = _QUOTA_EXHAUSTED_UNTIL.pop(cb_key, None)
        had_strikes = _QUOTA_STRIKES.pop(cb_key, None)
        if had is not None or had_strikes is not None:
            _quota_save_state()


def get_quota_skip_stats() -> Dict[str, Any]:
    """Snapshot of currently quota-skipped (account,model) pairs for ops visibility."""
    with _QUOTA_LOCK:
        now = time.time()
        return {
            "skipped": {k: round(v - now, 1) for k, v in _QUOTA_EXHAUSTED_UNTIL.items() if v > now},
            "strikes": dict(_QUOTA_STRIKES),
            "ttl_seconds": QUOTA_SKIP_TTL,
            "ttl_max_seconds": QUOTA_SKIP_TTL_MAX,
            "state_path": _QUOTA_STATE_PATH,
        }


# 启动即载入 —— 不接这一行, 持久化就只写不读, 等于没做。
_quota_load_state()


class SLOT(str, Enum):
    """Logical slot that maps to a specific model per provider."""
    CHAT = "chat"
    EXTRACTION = "extraction"
    SIMPLE_TEXT = "simple_text"
    INSIGHTS = "insights"
    CHART = "chart"
    MAPPER = "mapper"
    REASONING = "reasoning"
    VL = "vl"
    WAREHOUSE_VL = "warehouse_vl"
    REVIEW = "review"
    # 读概率决策 (2026-10-02): 选项编字母, 读首 token 的 top_logprobs 当概率。
    # 契约在 logprobs 上, 不在正文上 —— 见 `_LOGPROB_VERIFIED` 与 `_validate_output`。
    DECISION = "decision"


# ─── Slot → per-provider model name ───
# May 14 2026 — added aliyun_c (3rd Aliyun bailian account, brand-new free
# quota intact). May 13 2026 mid-month re-audit + #580 Option 2 simplification.
#
# Audit sources (per `tests/qa-llm-quota/audit-matrix.md`):
#   1. Live SKU probe vs prod keys.
#   2. Steve console-screenshot audit (Aliyun bailian + Zhipu open.bigmodel).
#
# Working free SKUs in use:
#   aliyun_c: NEW account May 14 2026 — SKU choices driven by speed+quality
#             benchmark (scripts/benchmark-llm-account.py, results in
#             tests/qa-llm-quota/2026-05-14-aliyun-c-benchmark.md). For each
#             SLOT, 4-6 allowlist-approved candidates were run 3× with a
#             representative prompt; the winner per SLOT was chosen on
#             combined latency + output quality:
#               CHAT      : qwen-flash               (1.4s, clean concise, no hallucination)
#               INSIGHTS  : qwen-flash               (1.2s, 1-sentence精炼洞察, 26 tokens)
#               CHART     : qwen-turbo               (1.1s, valid compact JSON; glm-5 was 60s)
#               MAPPER    : qwen-turbo               (1.2s, correct mapping direction)
#               REASONING : deepseek-v4-pro          (22.7s, best depth+structure; acceptable
#                                                    latency for non-interactive REASONING)
#               VL        : qwen3-vl-plus-2025-12-19 (only allowlist VL option;
#                                                    -2025-05-07 is 404 NOSKU on new accounts)
#               REVIEW    : qwen3-max-2026-01-23     (9.3s, concise+complete;
#                                                    deepseek-r1-distill-qwen-32b emitted EMPTY
#                                                    output on benchmark — broken for REVIEW)
#             aliyun_c sits at chain HEAD so its fresh quota consumes first
#             before aliyun_b/a deplete.
#
#             ⛔ HARD CONSTRAINT (Steve May 14 2026): aliyun_c may use ONLY
#             SKUs from Steve's allowlist screenshot. Any SKU outside that
#             list must NOT be added on this account without re-confirmation,
#             even if the API allows it. If quota on these 7 ever exhausts,
#             fall through to aliyun_b/a per the chain — do not silently swap
#             in another C-account SKU.
#
#             ↑ RE-CONFIRMED + EXPANDED (Steve May 31 2026): c's original cheap
#             SKUs (qwen-flash CHAT/INSIGHTS, qwen-turbo CHART/MAPPER,
#             deepseek-v4-pro REASONING) hit FREE-TIER EXHAUSTED (403
#             AllocationQuota.FreeTierOnly). Live probe confirmed these strong
#             SKUs have INTACT free pools on C and Steve approved adding them to
#             the c allowlist: qwen-plus (CHAT), qwen3-max (INSIGHTS/CHART),
#             qwen3-235b-a22b (MAPPER), deepseek-v3 (REASONING). VL
#             (qwen3-vl-plus-2025-12-19) + REVIEW (qwen3-max-2026-01-23) still
#             intact, unchanged. The "do not silently swap" rule still holds —
#             any FURTHER c SKU change needs Steve re-confirm + a fresh probe.
#   aliyun_b: qwen-max (CHAT), qwen3.6-35b-a3b (INSIGHTS), glm-5 (CHART),
#             qwen3.5-122b-a10b (MAPPER), qwen3.5-397b-a17b (REASONING),
#             qwen3-vl-plus-2025-12-19 (VL), qwen-max (REVIEW — May 14 fix:
#             was deepseek-r1-distill-qwen-32b which emits EMPTY output on
#             REVIEW prompts, universal bug; see SLOT.REVIEW comment)
#   aliyun_a: qwen3.6-max-preview (CHAT), qwen3.6-35b-a3b (INSIGHTS),
#             glm-5 (CHART), qwen3.5-122b-a10b (MAPPER),
#             qwen3.5-397b-a17b (REASONING + REVIEW),
#             qwen3-vl-plus-2025-12-19 (VL)
#   zhipu   : glm-4.5-air (most slots — 6.5M model-specific pool, NOT in 通用池),
#             glm-4.6v (VL — 6M model-specific pool)
#   aliyun_a_deepseek: deepseek-v4-pro (5 slots; None for VL/REVIEW).
#                      Same endpoint+key as aliyun_a, different model class.
#                      DashScope-hosted deepseek-v4-pro has its own free pool
#                      (~999K/month on Aliyun-A per Steve audit), independent
#                      of the qwen-* pool that aliyun_a consumes.
#
# Chain — 5 providers, all free:
#   aliyun_c → aliyun_b → aliyun_a → zhipu → aliyun_a_deepseek
#
# Why no DeepSeek-official tail any more (#580 Option 2): account balance 0
# across all SKUs, 402 fell through "Other errors" path but never reached a
# next provider (end of chain), making the 5th slot a no-op. With
# `aliyun_a_deepseek` already covering DeepSeek-class quality via free quota,
# DeepSeek-official is redundant. Removed (see #580, PR docs/issue-580-…).
# If a paid cross-vendor fallback is needed again, top up DeepSeek balance
# + re-add `"deepseek"` chain entry — entire removal was 1 file.
#
# Triggered by prod incident "All providers exhausted for chat" 2026-05-13.
#
# Each provider's 403/429/402 triggers fallback per `_is_quota_exhausted`.
# DeepSeek-official balance-0 returns 402 'Insufficient Balance' — issue #581
# added that case so the chain logs WARNING quota-exhausted instead of generic
# ERROR before exhausting cleanly.
# =====================================================================
# Free-tier deep fallback chains — rebuilt 2026-05-31 (Steve directive:
# "每个 slot 至少 10 个 fallback, 把所有可用免费模型都串进 fallback").
#
# ⛔ HARD RULE: EVERY (account, model) below MUST be a model that is FREE +
# "免费额度用完即停 = 已开启" on THAT account per the DashScope console (recorded
# in memory reference_dashscope_free_model_allowlist). A code NOT on the
# account's free-enabled list = PAID billing. With 已开启 ON, an exhausted free
# model returns 403 AllocationQuota.FreeTierOnly → router falls to the NEXT
# entry, never billing paid. A long chain = keep trying free models across all
# 3 aliyun accounts + zhipu until one has quota; only "every free model on
# every account exhausted" surfaces an error — a paid charge is structurally
# impossible (no paid SKU is ever in a chain).
#
# Most text slots = slot-tuned HEAD + shared _TEXT_TAIL (deduped). MAPPER is
# intentionally narrower: JSON classification must fail fast instead of
# cascading through expensive/slow Max, DeepSeek and Kimi models.
# Order: aliyun_c (freshest, exp 2026/08) → aliyun_b → aliyun_a (small free
# list) → tencent (TokenHub free trial) → zhipu (independent GLM pool). VL slot
# uses a vision-only chain.
#
# tencent (TokenHub, added 2026-06-01): 腾讯云 TokenHub 90-day free trial — 语言
# 模型 50万-100万 token 免费额度 (OpenAI-compatible, base
# https://tokenhub.tencentmaas.com/v1, Bearer key from env LLM_TENCENT_API_KEY).
# Probed-free codes: deepseek-v4-pro / deepseek-v4-flash / glm-5.1 / glm-5 /
# kimi-k2.6 / qwen3.5-flash / minimax-m2.7. TokenHub free trial is "用完即停"
# like aliyun (Steve 2026-06-01) — when the 90-day window / token quota is
# consumed it STOPS; it does NOT silently fall to account-balance billing. So
# tencent is structurally as safe as aliyun (no paid SKU reachable) and is
# placed by QUALITY, not buried in a never-reached deep tail: deepseek-v4-pro
# (best free reasoner, FREE on TokenHub, NOT free on aliyun) HEADS the REASONING
# + INSIGHTS slots, and tencent fast models (qwen3.5-flash / deepseek-v4-flash /
# glm-5.1) sit 2nd on CHAT/MAPPER/CHART/REVIEW so the trial quota is actually
# used before it expires. High-freq CHAT/MAPPER still LEAD with a proven aliyun
# fast model (latency); the circuit breaker auto-skips tencent if it ever flakes.
# Remaining tencent codes (kimi-k2.6 / minimax-m2.7) live in _TEXT_TAIL. Re-audit
# when the 90-day trial expires. NOTE: deepseek-v4-pro is FORBIDDEN on aliyun (no
# free list) but FREE on tencent — the rule is aliyun-scoped, $0 on TokenHub.
#
# ⚠️ NEVER add (NOT free-enabled, would bill): aliyun deepseek-v4-pro (no free list);
# glm-5 on B (only glm-4.5/4.6/4.7 free on B; glm-5 IS free on C); qwen3.7-max /
# qwen3.7-max-preview / qwen3.7-max-2026-05-20 (C/A 未开启 → bill when exhausted);
# any bare max-class on A (A free list is tiny: see _A_FREE below).
# Free quotas EXPIRE (A: 2026/06-08, B/C: 2026/07-08) → re-audit + rotate; when a
# model 403s persistently, confirm it's still on the console free-enabled list.
# =====================================================================


def _dedup_chain(pairs: List[Tuple[str, str]]) -> List[Tuple[str, str]]:
    seen: set = set()
    out: List[Tuple[str, str]] = []
    for ac, m in pairs:
        if (ac, m) not in seen:
            seen.add((ac, m))
            out.append((ac, m))
    return out


# ══ 2026-11-25 (B467) 阿里云 A、C 免费额度的两条链 ══ 同一型号先 A 后 C; 顺序就是最终顺序(`_build_chain` 不重排)。
# Retain eligible models already present in the quality and vision slots.
_FREE_QUALITY = _FREE_VISION

_TEXT_TAIL: List[Tuple[str, str]] = [
    # 🔴 2026-11-03: 追加自有机器上的本地模型作**最后一跳**(同时在 `_ABSOLUTE_LAST` 里, 结构键保证
    #    排最后)。动机: 11-03 探针 aliyun_c 400 Arrearage、b 与 a 的 4 个专用条目 403, 文本槽实际
    #    只剩 aliyun_a 一个账号。读数(合成提示词 10 意图 + 10 分析, 同台对照 aliyun_a flash):
    #    qwen3:8b 意图 10/10 / 分析 9/10, 与 flash 持平; 首 token ~0.1-0.3s, ~49 tok/s,
    #    并发 2 串行。运维与回落见 docs/ops/local-llm-canada-mini.md。
    #    ⛔ 它不是「多一条付费后备」: 机器离线 ⇒ 连接失败 ⇒ call_chain 照常抛 LLMChainExhausted
    #       并逐条列出原因, 不静默降级。
    ("local_canada", "qwen3:8b"),
    # (原此处的 zhipu/glm-4.5-air 及其「必须留在最后一位」的 08-09 事故判据, 迁到
    #  `_ABSOLUTE_LAST` 注释里存档 —— 那条判据针对的候选已不在册, 机制仍在。)
]

# ══ 资格层 ══════════════════════════════════════════════════════════════
# 下面三个名单是**人写的实测结论**, 独立于 _SLOT_POOLS 的定义 —— 闸拿它们
# 比对池内容时两边来源不同, 不是恒真式。

# 实测慢(关思考档 > 4s 或真实负载击穿 12s 交互预算)。禁止进交互槽的池。
# ⚠️ tencent/minimax-m2.7 也在此列, 但它属于 _TEXT_TAIL 地板, 由 _build_chain
#    单独追加, 不受本名单约束 —— 地板的职责是"前面全挂了还能答", 慢于不答。
_SLOW_MODELS: frozenset = frozenset({
    "deepseek-r1",                     # 8.6s 空载 / 13-25s 真实 REVIEW 负载
    "deepseek-r1-0528",                # 12.1s
    "qwen3-235b-a22b-thinking-2507",   # 9.5s
    "kimi-k2-thinking",                # 5.2s
    "qwen3.7-max-preview",             # 6.0-8.5s (2026-08-13 aliyun_c 实测 67s)
    "minimax-m2.7",                    # 6.7s (地板, 见上)
    # ── 2026-08-13 新增, 均为当天实测 ──
    "mimo-v2.5-pro",                   # 10.2s (tencent)
    "doubao-seed-2-0-pro-260215",      # 12.5s (ark)
})

# 开思考会返回空 content 或极慢 → 只进 profile 里 enable_thinking=false 的槽。
# 2026-08-09 实测: glm-4.6 推理档 44s / qwen3.6-plus-2026-04-02 17.8s /
# qwen3.5-plus-2026-02-15 21.1s (关思考档全部 ~1s)。
_THINKING_OFF_ONLY: frozenset = frozenset({
    "glm-4.6", "qwen3.6-plus-2026-04-02", "qwen3.5-plus-2026-02-15",
    # 2026-08-12: 不带日期的 qwen3.6-plus 与上面那个快照是同一模型的两个计费条目,
    # 开思考的病同源(快照实测 17.8s), 归同一档 —— 不等它在生产上先慢一次再补。
    "qwen3.6-plus",
})

# 关思考会 400 → 只能进 REASONING(其 profile 为 {}, 不设 enable_thinking)。
# 2026-08-09 实测 aliyun_c/MiniMax-M2.5: 关思考 400, 开思考 3.6s OK。
_REASONING_ONLY: frozenset = frozenset({"MiniMax-M2.5"})


# ══ 候选池 ══════════════════════════════════════════════════════════════
# INSIGHTS 与 REVIEW 共用同一个质量档池: 两者判据逐字相同(质量优先 + 关思考档
# ≤4s), 各写一份 21 行迟早漂移成两张不一致的表。将来若真分化(例如 REVIEW 需要
# 更强的多轮上下文继承能力, 见 2026-08-09 的判别实验), 再从这里拆开。
_QUALITY_TIER_POOL: List[Tuple[str, str]] = [
    # 🔴 2026-10-07: 本池**为空**。原有两条 aistore/DeepSeek-V4-Flash-A 与
    #    deepseek/deepseek-v4-flash 随账号出局删除; INSIGHTS/REVIEW 的链全部来自
    #    `_TEXT_TAIL`(aliyun 三账号 qwen3.8-flash)。下面是历史注释, 存档。
    # 🔴 2026-08-13 清空重建: 上一版 13 个条目**今天实测全部 403**(见 _SAFE_MODELS
    #    段落)。不是"淘汰几个", 是这个池一个活口都不剩 —— aliyun 三个账号今天只剩
    #    4 类模型有额度, 其中 qwen3.5-ocr 是 OCR SKU、另外三个都是 _THINKING_ONLY,
    #    没有一个能进"关思考 ≤4s"的质量池。
    #
    # ⚠️ 于是本池现在**全部是非 DashScope 的条目**。这是事实, 不是选择:
    #    质量档 = 关思考、≤4s、通用文本。今天满足这三条的只有这两个。
    #
    # ⛔ tencent/kimi-k2.7-code-highspeed 一度进过本池, 同日移出:
    #    llm_capability_rank 实测 **0/6 全 http400**(0.5s —— 快是因为它根本没在
    #    干活)。它仍在 _SAFE_MODELS(owner 控制台确认 + 计费安全), 只是进不了链。
    # DeepSeek 官方 (2026-08-15): 6/6 契约, 中位 1.06s —— 关思考、≤4s、通用文本,
    # 三条都满足。它是 aistore/DeepSeek-V4-Flash-A 9-13 到期后的**对位替代**。
    # (2026-10-07 删: 401 key 无效。)
]

# 每个槽只声明「够资格」的候选。⛔ 这里的顺序**不是**最终链顺序 ——
# 它只在「同一到期日」时生效(_build_chain 用稳定排序), 表达的是质量优先级。
# 跨到期日的先后由 _build_chain 按到期日升序算, 人不要在这里排。
# ══ 2026-11-12 付费两家的**可选**备选 (LLM-PROVIDER-SWITCH) ════════════════════════════
# 默认不进链: `_build_chain` 先把它们从池里拿出来, 只有 `_paid_generative_enabled` 为真时才追加在
# 阿里云 + 本地之后。下面的分档是当天探针的结论(读数见 `_REGISTRY_AUDIT_PROBE`), 留作启用时的顺序。
#   快档 (CHAT / SIMPLE_TEXT)        Claude Haiku 5.5 → GPT-5.4 nano
#   质量档 (INSIGHTS / REVIEW / REASONING) Claude Haiku 5.5 → GPT-5.4 mini
#   严格 JSON (CHART / MAPPER)        GPT-4.1 mini → Claude Haiku 5.5
#     · GPT-4.1 mini 非推理, 原生 json_object + temperature 0 + seed —— 这两个槽的 profile 正是这三样;
#       Claude 5 不接受 temperature<1(400)也没有 json_object, 只能靠槽位 JSON 校验兜住, 所以排第二。
_FAST_TEXT_POOL: List[Tuple[str, str]] = [
    ("anthropic", "claude-haiku-5-5"),
    ("openai", "gpt-5.4-nano"),
]
_QUALITY_TEXT_POOL: List[Tuple[str, str]] = [
    ("anthropic", "claude-haiku-5-5"),
    ("openai", "gpt-5.4-mini"),
]
_STRICT_JSON_POOL: List[Tuple[str, str]] = [
    ("openai", "gpt-4.1-mini"),
    ("anthropic", "claude-haiku-5-5"),
]


# 2026-12-01 Q1 (Steve 改判): AI 抽取 / simple_text / 图表 / mapper 四个槽的备用 = 有序降级链:
#   ① B 账号白名单里的全部免费型号(下面 `_Q1_B_FALLBACK_ORDER`, 任一个 403 额度用完/熔断就跳下一个)
#   ② 本地四档 27B → 14B → 8B → 4B(`_Q1_LOCAL_LADDER`, 仓库里没有部署的档位 pair=None, 不进链)
#   ③ qwen3.8-flash / A 的 qwen-max 系列照旧禁用(`is_paid_denied` ∧ `_refuse_reason`)。
# ⛔ 这里只是「想用哪几个、什么顺序」, 不是第二份白名单: 真正放不放行只看 `DECISION_ALIYUN_ALLOWLIST`
#    (`_refuse_reason` 在 call_chain 里每一跳先判; `_validate_free_quota_chain` 在建链时再判一次),
#    且 test_q1_b_fallback_slots 钉住「本表 == 白名单里 B 的 compatible 型号」, 两份漂开就红。
_Q1_B_FALLBACK_ORDER = [
    ("aliyun_b_vl", "qwen4-max"),
    ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
    ("aliyun_b_vl", "kimi-k3.1-pro"),
    ("aliyun_b_vl", "deepseek-v4.1-flash"),   # 12-13 到期, 排最后
]

# 本地四档(档位, 路由 pair, 位置/跳过原因)。都跑在两台 Mac mini 的 ollama 上(不是 GPU 机器), 2026-12-01 只读实测:
#   27B  Canada mini 16K 变体按 LLM_LOCAL_27B_MODEL 可选启用，进对话和抽参链。
#   14B  Aurora mini aurora_chart/qwen3:14b 网关(单次 1.8s)。⛔ 不进任何槽链(Steve 12-01 定: 本地降级链不用 Aurora; 守卫 test_llm_router_aurora_chart 同) ⇒ pair=None 跳过。
#   8B   Canada mini local_canada/qwen3:8b @47 回环 11437 反向隧道, 常驻加载, 单次 0.27s。
#   4B   两台 mini 的 ollama 里都没有 4B ⇒ 未部署, 跳过。
# 「可用」不写死, 每次调用时按推理服务信号判: provider 配置缺失(服务地址/token 没配) → empty_api_key 跳过;
# 网关 429 / 本地并发满 → local_busy 跳过(Aurora 白天还给 F006 用); 连不上 / 超时 / 空输出 → 记错换下一档。
_Q1_LOCAL_LADDER: List[Tuple[str, Optional[Tuple[str, str]], str]] = [
    ("27b", _LOCAL_27B_PAIR, "Canada mini 16K 变体，对话及抽参；未设置 LLM_LOCAL_27B_MODEL 时跳过"),
    ("14b", None, "Aurora 隔离(Steve 12-01 定: 本地降级链不用 Aurora; Aurora 白天给 F006 老板问题和黑湖复核用): 跳过"),
    ("8b", _LOCAL_PAIR, "Canada mini local_canada/qwen3:8b @47 回环 11437 反向隧道"),
    ("4b", None, "两台 mini 均无 4B: 未部署, 跳过"),
]
_Q1_LOCAL_LADDER_PAIRS: List[Tuple[str, str]] = [pair for _, pair, _ in _Q1_LOCAL_LADDER if pair is not None]
# 8B 已在 `_TEXT_TAIL` 绝对置底; 14B 因 Aurora 隔离不进链, 故这里目前为空(保留机制, 将来 14B 放行时只改上表)。
_Q1_LOCAL_EXTRA = [pair for pair in _Q1_LOCAL_LADDER_PAIRS if pair not in (_LOCAL_PAIR, _LOCAL_27B_PAIR)]
_Q1_LOCAL_27B = [_LOCAL_27B_PAIR] if _LOCAL_27B_PAIR and _LOCAL_27B_PAIR != _LOCAL_PAIR else []


def local_tier_status() -> List[Dict[str, object]]:
    """四档本地的当下状态(给验收/报告用): 未部署 / 配置缺失(跳过) / 已配置。不发请求。"""
    out: List[Dict[str, object]] = []
    for tier, pair, where in _Q1_LOCAL_LADDER:
        if pair is None:
            state = "not_deployed"
        else:
            state = "configured" if _provider_config(pair[0])[1] else "skipped_unconfigured"
        out.append({"tier": tier, "pair": pair, "where": where, "state": state})
    return out


_SLOT_POOLS: Dict[SLOT, List[Tuple[str, str]]] = {
    SLOT.CHAT: (_Q1_B_FALLBACK_ORDER + _QWEN4_35B_TEXT_PAIRS
                + _Q1_LOCAL_27B + _FAST_TEXT_POOL),
    # B803 (2026-12-16): 27B 不进抽参链。47/mini 实测: 抽参提示词 450-825 token, 27B 读 111 token/s、写 23.5 token/s,
    # 新提示词要 6.4-9.2 秒, 单跳上限 4 秒 ⇒ 12-14 20:21 起未命中缓存的 98 次里 97 次被截断, 且与 CHAT / INSIGHTS
    # 共用的按型号熔断被它打开。抽参直接走 8B。要放回: 这里和 `_build_chain` 的 large 各加回一处。
    SLOT.EXTRACTION: (_Q1_B_FALLBACK_ORDER + _QWEN4_35B_TEXT_PAIRS
                      + _Q1_LOCAL_EXTRA + _FAST_TEXT_POOL),
    # SIMPLE_TEXT — low-risk rewrite / summary / classification only.
    # ⚠️ 它「低风险」不代表可以没有兜底: 低风险指的是**任务**, 不是**可用性**。
    SLOT.SIMPLE_TEXT: _Q1_B_FALLBACK_ORDER + _Q1_LOCAL_EXTRA + _FAST_TEXT_POOL,
    # CHART — 紧凑 JSON (关思考 + json_object)。与 CHAT 同一批快模型。
    # 12-11 (CHART-SLOT-FREE-1211): 47 上 B 四个型号全部额度用完, 链上实际只剩 8B, 8B 忙 6 秒即整链失败。
    # B 白名单之后接严格 JSON 档实测过的 C、B 35B; 8B 仍由本地优先挪到链头。27B 不进: 见回执(单并发、
    # 与 CHAT / EXTRACTION / INSIGHTS 共用按型号的熔断, 没有严格 JSON 档读数, 探针额度已用完)。
    SLOT.CHART: _Q1_B_FALLBACK_ORDER + _QWEN4_35B_STRICT_JSON_PAIRS + _Q1_LOCAL_EXTRA + _STRICT_JSON_POOL,
    # MAPPER — 短 JSON 字段映射。契约是「短 JSON, 快而有界」, 由
    # test_mapper_uses_bounded_fast_models_without_max_or_reasoners 强制:
    # 池内不得含 _THINKING_ONLY / _SLOW_MODELS / Max 档。
    #
    # ⛔ 往本池加模型前先读这条(2026-08-10 生产事故, PR #2411): 当时因为某模型在
    #    **REVIEW** 槽的真实 prompt 上打分 3/3 就把它加进 MAPPER, 次日按 MAPPER
    #    的契约又移除。判据: **一个模型在 A 槽表现好, 不构成把它放进 B 槽的理由**
    #    —— 槽的契约(延迟上界 / 成本 / 是否强制 thinking)先于打分。
    #
    # ⛔ 同理, 2026-08-13 新进白名单的 4 个 tencent 特化 SKU(hy-mt2-lite/plus 是
    #    机器翻译, hy-role / hunyuan-role-latest 是角色扮演)虽然是**目前唯一的
    #    亚秒级活口**(0.68-0.81s), 也**没有**放进任何池 —— 它们连 llm_capability_rank
    #    都没跑过, "快"不是"会输出合契约的 JSON"的证据。要用先测。
    # 池内约束(非 _THINKING_ONLY / 非 _SLOW_MODELS / 非 Max 档)由
    # test_mapper_uses_bounded_fast_models_without_max_or_reasoners 守。
    # 12-11 (CHART-SLOT-FREE-1211): 与 CHART 同时接 C、B 35B —— 按上面的规矩, 不是因为 CHART 测过,
    # 而是 MAPPER 自己的真实提示词在同一参数档上单独探过(见 `_QWEN4_35B_STRICT_JSON_PAIRS`)。
    SLOT.MAPPER: _Q1_B_FALLBACK_ORDER + _QWEN4_35B_STRICT_JSON_PAIRS + _Q1_LOCAL_EXTRA + _STRICT_JSON_POOL,
    # INSIGHTS / REVIEW — 共用质量档池, 见上方 _QUALITY_TIER_POOL 定义。
    # 2026-12-01 与 Q1 四槽同口径: B 白名单(_Q1_B_FALLBACK_ORDER)在前 → 本地 8B。
    # 12-11 (PHASE 1b): 上面的云端全部额度用完时，上传表问数的规划落到 8B，产出的计划多数不合法。
    # 云端之后接 C、B 的 35B；INSIGHTS 另在 8B 之前接 27B。REVIEW 是离线批量评审，不占 27B。
    SLOT.INSIGHTS: (_Q1_B_FALLBACK_ORDER + _FREE_QUALITY + _QWEN4_35B_TEXT_PAIRS + _Q1_LOCAL_27B
                    + _QUALITY_TIER_POOL + _QUALITY_TEXT_POOL),
    SLOT.REVIEW: (_Q1_B_FALLBACK_ORDER + _FREE_QUALITY + _QWEN4_35B_TEXT_PAIRS
                  + _QUALITY_TIER_POOL + _QUALITY_TEXT_POOL),
    # REASONING — 允许慢, profile 为 {} (不设 enable_thinking)。
    # aliyun 今天仅存的 4 类模型里有 3 类是 _THINKING_ONLY, 它们只能落在这里。
    SLOT.REASONING: [
        *_FREE_QUALITY,
        *_QUALITY_TEXT_POOL,
        # ⛔ ("aliyun_c", "qwen3.7-max-preview") **不进任何池**: 同一型号在 aliyun_a
        #    上 4.6s, 在 aliyun_c 上实测 **66.9 秒** —— 超过 call_chain 的 30s 总预算,
        #    选中它等于这一跳必然超时, 还会把后面候选的预算一起吃掉(见 _TEXT_TAIL
        #    里 08-09 那次连坐熔断)。它仍在 _SAFE_MODELS(控制台有 702,349 额度、
        #    探针 200), 只是没有任何槽的契约容得下 67 秒。
        #    📌 判据: **同一个模型在不同账号上的延迟可以差一个数量级** —— 延迟必须
        #       按 (账号, 模型) 量, 不能按模型名推。
        # A1(2026-08-15): A2 删掉 aliyun×3 + tencent 之后本池会变空 ——
        # 七个槽统一成 aistore -> deepseek -> zhipu, 这里补上前两条
        # (zhipu 由 _TEXT_TAIL 兜底, 不必在池里重复声明)。
        #
        # ⚠️ 本槽 profile 是 `{}`(**思考开着**), 预算 **30s** ——
        #    detector.py:1496 是它唯一的产品调用点, 不传 timeout
        #    ⇒ call_chain 默认 30s。⛔ **不许拿 6.0s 判它**(那是餐饮 T3 链的
        #    预算)。该 profile 下实测: aistore 8.03-8.95s / deepseek 7.26s /
        #    zhipu 11.49s ⇒ 三条都在契约内。
        #
        # 🔴 统一的是「用哪些模型」, ⛔ 不是「怎么调用它们」: 本槽的 `{}` 与
        #    chart/mapper 的严格 JSON、chat 等的 enable_thinking:False 必须
        #    保持区分 —— 把 profile 也统一等于让 reasoning 丢掉思考。
        # (2026-10-07: 原有 aistore / deepseek 两条随账号出局删除, 本池为空,
        #  链 = `_TEXT_TAIL`。)
    ],
    # VL — 2026-09-15 重新接上(OPS-VL-SLOT-QWEN38-FLASH-20260915, Steve 拍板)。
    #
    # 上一版是**空链**, 理由是 owner 2026-08-09 拍板「业务用不到 VL(prod 7 天仅 1 次
    # 真实调用)」。那个前提没了: 拍照核验(耳标识别 / 肉品外观初评, PR #791)
    # 把 VL 变成一条产品路径, prod 上 `/api/llm/vision` 因此对每个请求都 500。
    #
    # 2026-11-25 (B467): 换成 A、C 免费额度模型, 型号和顺序见 `_VL_DEFAULT_CHAIN`。免费额度按账号算, 换账号就是换一份额度。
    # 顺序与模型都由 env 决定(`LLM_VL_CHAIN`), 但只能在
    # `_VISION_VERIFIED` 登记过的组合里挑 —— 见 `_vl_pool()` 上方的说明。
    # 12-11 (VL-FREE-1211): C、B 的 qwen4-35b-a3b(免费额度到 2027-03-05)。它们不走 `LLM_VL_CHAIN`:
    # 环境变量仍然点不进白名单以外的组合。
    SLOT.VL: _vl_pool() + _QWEN4_35B_VISION_PAIRS,
    # 仓库识图: 保留已验过的视觉候选, 由 c2 免费额度白名单约束。
    SLOT.WAREHOUSE_VL: [
        # 2026-11-12: Sonnet 5.5 排头(仓库图要认货架 / 区域, 历史上弱模型在真实链路漏过货架),
        #    另一家 GPT-5.4 mini, 再退 Haiku。这两家缺省不启用，12-17 移除 A/C Kimi 后默认空链。
        ("anthropic", "claude-sonnet-5-5"),
        ("openai", "gpt-5.4-mini"),
        ("anthropic", "claude-haiku-5-5"),
        *_FREE_QUALITY,
        *_vl_pool(),
    ],
    # DECISION — 读概率决策 + 意图粗选。只收 `_LOGPROB_VERIFIED` 里登记过的组合,
    # 顺序即书写顺序(免费额度条目不重排, 见 `_FREE_QUOTA_ACCOUNTS`)。
    # 2026-11-12: 读概率候选之后追加另一家的生成型候选(只服务粗选 / 交际目的两次短 JSON)。
    SLOT.DECISION: _decision_pool() + [_LOCAL_PAIR],
}

# 绝对置底 —— `_build_chain` 排序键的第 2 位, 优先于能力档/延迟档/到期日。
# 🔴 2026-10-07: **当前为空**。唯一的成员 zhipu/glm-4.5-air 随账号出局删除。
#    机制保留(删条目不删机制): 它是「必须排最后」这类不变量的唯一结构载体,
#    由 test_llm_router_registry.py::test_absolute_last_mechanism_still_sinks_its_members
#    用合成成员钉住, 免得空集合让它悄悄失效。
# 存档(为什么需要它): 08-09 生产事故(PR #2411)证明 zhipu 在某些槽上会稳定超时,
# 而链是**串行且共享同一个总预算**, 它排在前面会把后面本来 0.5-1.1s 就能答的
# 候选一起拖到超时、连续 2 次即熔断 60 秒(当天实测连坐 4 个健康候选)。
# ⛔ 往这里加条目 = 声明"这个候选只在其它全挂时才可接受", 需要同等级别的实测证据。
_ABSOLUTE_LAST: frozenset = frozenset({
    # 2026-11-03: 本地模型只在 aliyun 三账号都不可用时才轮到它(隧道 + 单并发, 比云端慢 ~2-3x);
    # 证据 = 同日合成基准, 见 `_TEXT_TAIL` 里那段。
    ("local_canada", "qwen3:8b"),
})

# VL 槽不追加文本地板 —— 文本模型看不见图片, 追加只会把「明确失败」变成
# 「拿一段瞎猜的文字冒充图片理解」。这个集合是 _build_chain 的唯一例外,
# 也是 test_every_text_slot_has_a_floor 的唯一豁免项。
#
# DECISION (2026-10-02) 同理: 契约是 top_logprobs, 而文本地板(当时是 zhipu)没有在这个
# 契约下测过 —— 追加它只会把「拿不到概率 → 明确失败, 调用方回旧路径」变成
# 「拿到一个没有概率的字母」。
_NO_TEXT_TAIL_SLOTS: frozenset = frozenset({SLOT.VL, SLOT.WAREHOUSE_VL, SLOT.DECISION})


#: 用免费额度的两个账号: 它们的条目按书写顺序排, 不按到期日重排(见 `_build_chain`)。
# 账号排序和 action logprobs 也覆盖独立 35B 授权，不依赖该账号是否还有通用额度。
_FREE_QUOTA_ACCOUNTS = frozenset(account for account, _ in (*_ALIYUN_FREE_QUOTA, *_QWEN4_35B_PAIRS))


def _action_logprob_chain() -> List[Tuple[str, str]]:
    # B qwen4 免费额度；路由不发 free-tier-only 标志，是否超额扣费取决于控制台「免费额度用完即停」。Steve 12-05 已确认 B 该开关为开；47 上经 drop-in 97-action-pool-b-qwen4.conf 置 =1（12-06 00:10 发布），12-11 Steve 再确认「是，保留」。代码默认仍为关，未改行为。
    enabled = os.getenv("LLM_ACTION_POOL_B_QWEN4", "0") == "1"
    pool = [p for p in _LOGPROB_ORDER if p in _QWEN4_35B_PAIRS and not _account_disabled(p[0], "decision")
            and (p[0] not in _B_ACCOUNT_NAMES or enabled)]
    logger.info("ACTION_LOGPROB_POOL pairs=%s", pool)
    return pool


# OperatingReportGenerator uses chat / chatForAnalysis(..., null), SmartBI uses insights.
_AURORA_ACCOUNT = "local_aurora_27b"
_AURORA_MAX_INFLIGHT = max(1, int(os.getenv("LLM_LOCAL_AURORA_27B_MAX_INFLIGHT") or "1"))
_local_lock = RLock()
_aurora_first = {}


def _requires_27b(slot: SLOT) -> bool:
    return slot in (SLOT.CHAT, SLOT.INSIGHTS) and not aliyun_enabled()


def _aurora_quiet_hours(now=None) -> bool:
    local = (now or datetime.datetime.now(datetime.timezone.utc)).astimezone(
        datetime.timezone(datetime.timedelta(hours=8)))
    minute = local.hour * 60 + local.minute
    return minute >= 23 * 60 + 30 or minute < 30


def _aurora_pair():
    model = os.getenv("LLM_LOCAL_AURORA_27B_MODEL", "").strip()
    if "27b" in model.lower() and all(_provider_config(_AURORA_ACCOUNT)):
        return (_AURORA_ACCOUNT, model)
    return None


def _build_chain(slot: SLOT) -> List[Tuple[str, str]]:
    """一个槽的最终链 = 阿里云 + 本地的基础链(排序见 `_sort_base_entries`) → 本地优先的槽把本地挪到链头
    → 付费两家(仅可选启用时)追加在最后。2026-11-12 Steve 定的格局, 见 `_PAID_ACCOUNTS` / `_LOCAL_FIRST_SLOTS`。"""
    entries = list(_SLOT_POOLS[slot])
    if slot not in _NO_TEXT_TAIL_SLOTS:
        entries += _TEXT_TAIL
    entries = [
        p for p in entries if not _account_disabled(p[0], slot.value)
        and (p not in _QWEN4_35B_PAIRS or _is_qwen4_text_fallback(slot.value, p))
    ]
    if not _cloud_enabled(slot.value):
        if slot in (SLOT.VL, SLOT.WAREHOUSE_VL):
            return []
        if _requires_27b(slot):
            pairs = [p for p in _Q1_LOCAL_27B if "27b" in p[1].lower()]
            aurora = _aurora_pair()
            if aurora and not _aurora_quiet_hours():
                pairs.append(aurora)
            return [p for p in pairs if not _account_disabled(p[0])]
        # Review joins the 27B slots only while base generation is local.
        large = slot is SLOT.REVIEW  # EXTRACTION 不带 27B: 见 _SLOT_POOLS 里 B803 的说明
        local = (_Q1_LOCAL_27B if large else []) + [_LOCAL_PAIR]
        return _dedup_chain([p for p in local if not _account_disabled(p[0])]
                            + [p for p in entries if p[0] not in _PAID_ACCOUNTS])
    paid = [p for p in entries if p[0] in _PAID_ACCOUNTS]
    base = [p for p in entries if p[0] not in _PAID_ACCOUNTS]
    # 2026-11-25 (B467): 免费额度模型按池里写的顺序排在前面, 不按到期日重排 —— 同一型号先 A 后 C,
    # 而决策槽的阈值是对链头量的, 链头不能因为到期日变动而换人。
    chain = ([p for p in base if p[0] in _FREE_QUOTA_ACCOUNTS]
             + _sort_base_entries([p for p in base if p[0] not in _FREE_QUOTA_ACCOUNTS]))
    if slot in _LOCAL_FIRST_SLOTS and _LOCAL_PAIR in chain:
        chain = [_LOCAL_PAIR] + [p for p in chain if p != _LOCAL_PAIR]
    extra = [p for p in paid if _paid_generative_enabled(p[0])]
    final = _dedup_chain(chain + extra)
    _validate_free_quota_chain(slot.value, final)
    return final


def _sort_base_entries(entries: List[Tuple[str, str]]) -> List[Tuple[str, str]]:
    """排序键 = (地板置底, 实测能力档, 到期日)。

    只有**有证据支撑**的那一档进排序键:

      1. 地板置底 —— 结构契约, 见下方行内注释
      2. 能力档 —— 实测达标 → 没测过 → 实测不达标 (见 `_capability_tier`)。
         唯一的实测依据是「这个 (账号,模型) 今天还答不答得出合契约的东西」。
      3. 到期日升序 —— use-it-or-lose-it, 原策略的合理内核, 保留。

    ⚠️ 这条修好了 2026-08-09 纯到期日排序的具体失败: `aliyun_c/deepseek-v3.2`
       08-13 到期(最早) → 排链头 → 而它实测 0/6 全 403 quota。排序键对
       「这个模型今天还活着吗」完全沉默。

    🔴 **2026-08-10 当天自我推翻的一版, 记在这里免得再犯**: 第一版排序键在
       能力档和到期日之间夹了一位**中位延迟升序**, 理由写的是「慢模型自然沉底」。
       它带来了一次真实回归 —— 回归电池同版本两轮**逐条相同的 61/85**
       (改动前 80/85)。

       根因是我自己在 `_CAPABILITY` 的注释里已经写明的事实: 契约是**地板题**,
       19 个候选 **18 个 6/6 满分**, 它区分不出模型强弱。18 个满分并列之后,
       排序**退化成了纯延迟升序** —— 也就是「最小最快的模型排最前」。链头因此
       从 glm-4.6 换成 qwen3-next-80b(0.8s), 而后者规划能力更弱。

       🔑 判据: **一个量, 你刚判定它区分不出 A, 就不能拿它去给 A 排序。**
          延迟是**约束**(超预算的不能进链), 不是**能力的代理**。快 ≠ 会规划。
       ⛔ 想真正「按能力排」, 需要一道会让好模型和更好的模型分开的题。现在没有
          —— 在有之前, 能力档只做「能不能用」这一件它做得到的事, 剩下的交回
          到期日。

    能力表超龄(>21 天) → 忽略能力档, 退回纯到期日排序(即旧行为)。陈旧读数
    不比没有读数好, 但**默默用陈旧读数**比两者都坏。

    稳定排序: 键全平手时保持 _SLOT_POOLS 里人写的顺序(= 人审的质量优先级)。
    """
    if _capability_stale():
        return _dedup_chain(sorted(entries, key=lambda p: _expiry_of(*p)))
    tail_set = frozenset(_TEXT_TAIL)
    return _dedup_chain(sorted(entries, key=lambda p: (
        # 地板置底**先于**能力档 —— 这一位不是排序偏好, 是结构契约:
        # test_every_text_slot_has_a_floor 要求 chain[-1] 永远是地板, 否则
        # aliyun 全部过期那天该槽会变空。旧版靠地板的 _FAR_FUTURE 到期日
        # 隐式实现同一件事; 能力档一旦能把某个 aliyun 条目沉到底(实测不达标
        # 的 deepseek-v3.2 就是), 那个隐式保证当场失效 —— 所以显式写出来。
        #
        # 同理第二位: `_ABSOLUTE_LAST` 绝对置底 (2026-08-13 补)。
        # 🔴 `_TEXT_TAIL` 里那条「zhipu 必须留在最后一位」的判据(08-09 生产事故:
        #    它超时会把后面 4 个健康候选一起连坐熔断)此前**只写在注释里, 没有被
        #    任何东西执行**。注释的原话是「这几条到期日都是 None, 稳定排序原样
        #    保留书写顺序 —— 顺序由这几行决定」, 但排序键在到期日之前还有能力档
        #    和延迟档两位; 一旦这两位不同, 书写顺序就完全不起作用。实测(08-13):
        #    zhipu 被算到链的**第 2 位**, 因为它有一条 08-12 的能力读数(1.0, 1.8s)
        #    而当天新进的候选还没测过 → 前者档次更高。
        #    ⚠️ 而守这条判据的 test_fast_non_dashscope_floor_precedes_the_slow_one
        #       断言的是 `_TEXT_TAIL` **这个列表的书写下标**, 不是 `_build_chain`
        #       输出的链 —— 它守的东西和真正决定行为的东西不是同一个。
        #    判据: **一条「必须排最后」的不变量只能由结构键保证, 不能指望它从
        #          一张会变的数据表里涌现出来。**
        1 if p in tail_set else 0,
        1 if p in _ABSOLUTE_LAST else 0,
        _capability_tier(*p), _plan_schema_tier(*p),
        _latency_band(*p), _expiry_of(*p))))


_LOCAL_FIRST_SLOTS = frozenset(SLOT(n) for n in _LOCAL_FIRST_SLOT_NAMES)


class _SlotModels(MutableMapping):
    """Resolve the live policy on access. Keep explicit overrides for isolated probes."""
    def __init__(self):
        self.overrides = {}

    def __getitem__(self, slot):
        key = (_cloud_enabled(SLOT(slot).value), slot)
        if key in self.overrides:
            return self.overrides[key]
        return _build_chain(SLOT(slot))

    def __setitem__(self, slot, pairs):
        key = (_cloud_enabled(SLOT(slot).value), slot)
        if pairs == _build_chain(SLOT(slot)):
            self.overrides.pop(key, None)
        else:
            self.overrides[key] = pairs

    def __delitem__(self, slot):
        del self.overrides[_cloud_enabled(SLOT(slot).value), slot]

    def __iter__(self):
        return iter(SLOT)

    def __len__(self):
        return len(SLOT)


SLOT_MODELS = _SlotModels()


# ═══════════════════════════════════════════════════════════════════════════
# Layer 3 — per-SLOT param profile (injected into every payload).
# Biggest lever: enable_thinking=false on fast slots. qwen3.5+/3.7 default thinking
# ON → wastes 10-20x latency + 1200-3561 reasoning tokens/call (measured on
# qwen3.7-max: 16.5s→1.1s, qwen3.5-flash: 11.6s→0.6s). thinking-only models can't
# toggle (skipped). json_object (CHART/MAPPER) needs enable_thinking=false + "json"
# in the prompt + no max_tokens (truncation = parse fail).
# ═══════════════════════════════════════════════════════════════════════════
_ALIYUN_KIMI_K3_TEMPERATURES: frozenset = frozenset({0, 0.0, 1, 1.0})

_ALIYUN_ACCOUNTS: frozenset = frozenset({
    "aliyun_a", "aliyun_a_deepseek",
    # 🔴 2026-09-15: VL 三账号(#793 新增)漏登 ⇒ `_apply_slot_params` 对 SLOT.VL
    #    从不下发 enable_thinking=false —— qwen3.8-flash 默认开思考, 真机拍耳标
    #    实测 389–1048 个 reasoning token, 6–14s, 尾部 >30s 撞三次超时 → 502。
    #    同图关思考 2.6–4.2s。形态 B: 槽 profile 写了「关」, 账号表没接上。
    "aliyun_a_vl", "aliyun_c_vl",
    # AI-REPORT-MODEL-UNAVAIL-1202: B(11-30 恢复)漏登 ⇒ B 的请求从不下发 enable_thinking=false / 不去 json_object。
    "aliyun_b_vl",
})

# 2026-11-25 (B467) 47 实测: DeepSeek V4.1 在 temperature=0 时返回的 top_logprobs 是「首选 0.0, 其余 -9999」,
# 概率恒为 1, 阈值失去意义。temperature=1 才是真概率。只影响读概率的调用(只看概率, 不用采样出来的那个字)。
_LOGPROB_UNIT_TEMPERATURE_MODELS: frozenset = frozenset({"deepseek-v4.1-flash-1017", "deepseek-v4.1-flash"})

# 2026-11-25 (B467) 47 实测: qwen4-max 带 response_format=json_object 时把要求的对象写成数组(6/6 错),
# 去掉这个参数就按提示词给对象(6/6 对, 裸 JSON)。合法性仍由 `_validate_output` 把关。
_NO_JSON_MODE_MODELS: frozenset = frozenset({"qwen4-max"})

_SLOT_PARAMS: Dict[SLOT, Dict[str, Any]] = {
    SLOT.CHAT:      {"enable_thinking": False},
    SLOT.EXTRACTION: {"enable_thinking": False},
    SLOT.SIMPLE_TEXT: {"enable_thinking": False},
    SLOT.INSIGHTS:  {"enable_thinking": False},
    SLOT.CHART:     {"enable_thinking": False, "json": True, "temperature": 0, "seed": 1234},
    SLOT.MAPPER:    {"enable_thinking": False, "json": True, "temperature": 0, "seed": 1234},
    # 🔴 2026-08-15: 由 `{}` 改成显式关思考。
    #
    # `{}` **从来不是「必须开思考」**, 是「不强制开、也不强制关」—— 上一版注释
    # 自己就写着「forced deep thinking (31-64s) times out call_chain's 30s
    # budget → fallback」。它之所以不强制**关**, 只有一个原因: `_REASONING_ONLY`
    # (= {"MiniMax-M2.5"}) 那类模型**关思考会 400**。
    # ⇒ 而那一类随 2026-08-15 账号收敛(A2)一起走了。实测本槽链上三个候选
    #   aistore/DeepSeek-V4-Flash-A · deepseek/deepseek-v4-flash · zhipu/glm-4.5-air
    #   **没有一个**在 `_REASONING_ONLY` 或 `_THINKING_ONLY` 里, 三个都接受关思考。
    #
    # 🔴 不改的后果是实测出来的(A6 悬崖模拟, 推 today 到 2026-09-14):
    #     All providers exhausted for reasoning:
    #       aistore/DeepSeek-V4-Flash-A: expired
    #       deepseek/deepseek-v4-flash: **invalid_empty**
    #       zhipu/glm-4.5-air:          **invalid_empty**
    #   —— 不是超时, 是**返回空正文**: 思考开着时 deepseek 把整个 max_tokens
    #   烧在 reasoning 上(ct=800 rt=800 content=0 finish=length), zhipu 同样。
    #   ⇒ aistore 一到期(9-13), 这个槽**一个候选都答不出来**。
    #
    # ⛔ 判据是「能不能答」, ⛔ 不是延迟 —— 三个候选的延迟一直都在 30s 预算内,
    #    而那正是上一轮读漏的那一格: 同一行读数里 `7.26s` 和 `content=0` 并排,
    #    只取了前者。
    #
    # ⚠️ 上一版注释说「callers needing extended thinking use call_chain_stream
    #    + pass it themselves」—— 本槽唯一的产品调用点 `detector.py:1496` 调的是
    #    `call_chain` 且不传 thinking ⇒ 它不需要开思考。
    SLOT.REASONING: {"enable_thinking": False},
    SLOT.VL:        {"enable_thinking": False},
    SLOT.WAREHOUSE_VL: {"enable_thinking": False},
    SLOT.REVIEW:    {"enable_thinking": False},
    # 读概率决策: 思考开着时首 token 是思考内容, 概率读不出来; temperature 0 让
    # 粗选那次生成稳定(决策那次只读概率, 不受采样影响)。
    SLOT.DECISION:  {"enable_thinking": False, "temperature": 0},
}


def _payload_mentions_json(payload: Dict[str, Any]) -> bool:
    """True if any message content mentions 'json' — required before enabling
    response_format:json_object (DashScope 400s otherwise: 'messages must contain
    the word json')."""
    for m in (payload.get("messages") or []):
        c = m.get("content")
        if isinstance(c, str) and "json" in c.lower():
            return True
        if isinstance(c, list):
            for part in c:
                if isinstance(part, dict) and "json" in str(part.get("text", "")).lower():
                    return True
    return False


# ── TokenHub per-model payload constraints (2026-07-30, measured with prod keys).
#
# These are provider-enforced rules the OpenAI-compatible schema cannot express, so
# they have to live here — `_normalize_payload_for_provider` was a passthrough and
# never knew tencent existed, which is why the models below were 100% unusable
# rather than merely slow.

# TokenHub rejects any temperature but 1 for the kimi family:
#   HTTP 400 400001 "invalid temperature: only 1 is allowed for this model".
# Keyed by model and applied ONLY on tencent — the same kimi on DashScope takes
# temperature=0 fine, so this is a service constraint, not a model constraint.
_TOKENHUB_FORCED_TEMPERATURE: Dict[str, float] = {
    "kimi-k3": 1.0,
    "kimi-k2.6": 1.0,
    "kimi-k2.5": 1.0,
}

# TokenHub M2.x ignores thinking.disabled, so these spend the entire
# allowance on `reasoning_content` and return an EMPTY `content` — the router then
# logs "output invalid (empty)" and falls back, i.e. they look broken when they are
# merely starved. Measured at max_tokens=500: finish_reason='length',
# completion_tokens_details.reasoning_tokens=500, content=''.
# 1600 is what made minimax answer in the probe; it is a FLOOR, never a cap.
_TOKENHUB_MIN_MAX_TOKENS: Dict[str, int] = {
    "minimax-m2.7": 1600,
    "minimax-m2.5": 1600,
}

# TokenHub uses two different thinking switches by model family. The public
# OpenAI-compatible shape alone is insufficient: Qwen3.5 explicitly requires
# enable_thinking=false, while GLM / DeepSeek / MiniMax-M3 use the common
# thinking={"type":"disabled"} object. Omitting either reproduced the production
# failure (20s Qwen timeouts or HTTP 200 with empty content); measured 2026-08-02.
_TOKENHUB_ENABLE_THINKING_MODELS: frozenset[str] = frozenset({
    "qwen3.5-plus",
    "qwen3.5-flash",
})
_TOKENHUB_THINKING_OBJECT_MODELS: frozenset[str] = frozenset({
    "deepseek-v3.2",
    "deepseek-v4-flash",
    "deepseek-v4-flash-202605",
    "deepseek-v4-pro",
    "deepseek-v4-pro-202606",
    "glm-5.1",
    "glm-5.2",
    "minimax-m3",
})

# Ark expresses "do not think" with its OWN field — `thinking: {"type": "disabled"}`
# — not DashScope's `enable_thinking`. This is not a micro-optimisation: with
# thinking left on, Ark answers the T3 prompt CORRECTLY (5/5) but in 8-66s, which
# is a timeout against the caller's 5s-per-provider budget. Switching it off took
# the same models to 1.2-5.0s and made five of them viable. Measured 2026-07-30 on
# all 8 reachable Ark models — none rejected the field.
_ARK_DISABLE_THINKING: Dict[str, Any] = {"type": "disabled"}

# ⚠️ 2026-10-07: zhipu / aistore / deepseek 三个账号已清出注册表与 `_provider_config`,
#    下面三张 thinking 翻译表及 `_apply_slot_params` 里对应的分支**刻意保留**
#    (与 08-15 收敛时同一条裁定: 删条目不删机制 —— #580 删 deepseek 时连 thinking
#    注入一起删了, 加回来差点 DOA)。它们今天不会被任何链走到。
# Zhipu's OpenAI-compatible endpoint uses the same object shape for GLM-4.5+
# (not DashScope's ``enable_thinking`` boolean).  Without this translation the
# model defaults to dynamic thinking and can spend the caller's entire output
# budget in ``reasoning_content``, leaving an empty ``content`` even on HTTP
# 200.  Keep the allowlist explicit so an older/future incompatible Zhipu SKU
# cannot inherit the parameter merely because it shares the provider account.
_ZHIPU_THINKING_OBJECT_MODELS: frozenset[str] = frozenset({
    "glm-4.5-air",
    "glm-4.6v",
})

# Shanghai Telecom AI Store accepts the common ``thinking`` object for all
# three admitted models.  Live probes also showed that this prevents the A
# DeepSeek endpoint from spending a short response budget on reasoning_content
# and returning empty content.
_AISTORE_THINKING_OBJECT_MODELS: frozenset[str] = frozenset({
    "DeepSeek-V4-Flash-A",
    "Qwen3-235B-A22B",
    "Qwen3-32B",
})

# DeepSeek 官方端点同样默认开 thinking, 必须显式关。
# 2026-08-15 实测(生产 prompt, with/without 对照):
#     不带该字段: 7.26s / 17.58s, completion=800 reasoning=800 content=0
#                 finish_reason=length  ← 把整个 max_tokens 烧在思考上, 返回空
#     带该字段  : 0.97s / 1.37s
# ⇒ 没有这个开关它**会**撞穿 6.0s 单跳预算并返回空 content。
#
# ⚠️ 这个注入并不是新东西: `_normalize_payload_for_provider` 的 docstring 记着
#    「The earlier DeepSeek-official `thinking.type=disabled` injection was
#    removed when deepseek-official was dropped from the chain (#580 Option 2)」
#    —— 随账号一起删的, 现在随账号一起回来。
_DEEPSEEK_THINKING_OBJECT_MODELS: frozenset[str] = frozenset({
    "deepseek-v4-flash",
    "deepseek-v4-pro",
})


# 2026-11-12: DashScope 私有字段 —— 发给 OpenAI 会 400, 发给 Anthropic 无意义。
_DASHSCOPE_ONLY_FIELDS: Tuple[str, ...] = ("enable_thinking", "enable_search", "extra_body", "thinking_budget")
# OpenAI 推理型号: max_tokens→max_completion_tokens, 不收 temperature/logprobs, 关思考 = reasoning_effort none
# (2026-11-12 探针: gpt-5.4-nano / mini 以 reasoning_effort=none 200)。
_OPENAI_REASONING_MODELS: frozenset = frozenset({"gpt-5.4-nano", "gpt-5.4-mini"})


def _apply_slot_params(slot: SLOT, account: str, model: str,
                       payload: Dict[str, Any]) -> Dict[str, Any]:
    """Apply the SLOT's param profile to a per-call payload (model already set).
    Returns a new dict. Provider-aware: enable_thinking is a DashScope param → only
    for aliyun + hybrid (non-thinking-only) models; TokenHub adds its own per-model
    sampling constraints (see the two maps above)."""
    prof = _SLOT_PARAMS.get(slot) or {}
    p = {**payload}
    is_aliyun = account in _ALIYUN_ACCOUNTS
    if "enable_thinking" in prof and is_aliyun and model not in _THINKING_ONLY:
        p["enable_thinking"] = prof["enable_thinking"]
        p.setdefault("enable_search", False)  # web-search off (latency/nondeterminism)
    if (account, model) == _LOCAL_27B_PAIR or account == _AURORA_ACCOUNT:
        for key in _DASHSCOPE_ONLY_FIELDS:
            p.pop(key, None)
        # Canada proxy defaults to none. Make the slot authoritative even if
        # the caller supplied a different effort. Aurora's API is unverified.
        if (account, model) == _LOCAL_27B_PAIR and prof.get("enable_thinking") is False:
            p["reasoning_effort"] = "none"  # Ollama OpenAI-compatible endpoint
    # json_object only when the prompt already mentions "json" (else 400) — avoids
    # breaking callers whose CHART/MAPPER prompt lacks the keyword.
    if prof.get("json") and _payload_mentions_json(p):
        # Preserve the business scope grammar only on the local chart model.
        fmt = p.get("response_format")
        schema = fmt.get("json_schema") if isinstance(fmt, dict) else None
        if not (slot is SLOT.CHART and (account, model) == _LOCAL_PAIR
                and isinstance(schema, dict) and schema.get("name") == "factory_business_scope"
                and fmt.get("type") == "json_schema"):
            p["response_format"] = {"type": "json_object"}
        p.pop("max_tokens", None)
        p.pop("max_completion_tokens", None)
    if "temperature" in prof:
        p["temperature"] = prof["temperature"]
    if is_aliyun and model in _NO_JSON_MODE_MODELS:
        p.pop("response_format", None)
    if is_aliyun and p.get("logprobs") and model in _LOGPROB_UNIT_TEMPERATURE_MODELS:
        p["temperature"] = 1
    # AI-REPORT-MODEL-UNAVAIL-1202 (12-02 47 实测): 阿里云 kimi-k3 只收 temperature 0 / 1.0(不传也 200);
    # 0.4 直接 400 ⇒ 问数解读等传 0.4 的调用每次都白走一跳。其它值不传, 用模型默认。
    if (is_aliyun and model.startswith("kimi-k3") and "temperature" in p
            and p["temperature"] not in _ALIYUN_KIMI_K3_TEMPERATURES):
        p.pop("temperature")
    if "seed" in prof and is_aliyun:
        p.setdefault("seed", prof["seed"])
    # Ark: translate the slot's thinking intent into Ark's own field. Only when the
    # profile actually asks for thinking off — a slot that wants reasoning (REASONING)
    # must keep it.
    if account == "ark" and prof.get("enable_thinking") is False:
        p["thinking"] = dict(_ARK_DISABLE_THINKING)
    # Zhipu GLM-4.5+ also requires the provider-specific object.  This belongs
    # after the Aliyun branch: never leak DashScope's ``enable_thinking`` into
    # Zhipu's OpenAI-compatible request.
    if (
        account == "zhipu"
        and model in _ZHIPU_THINKING_OBJECT_MODELS
        and prof.get("enable_thinking") is False
    ):
        p["thinking"] = {"type": "disabled"}
    if (
        account == "aistore"
        and model in _AISTORE_THINKING_OBJECT_MODELS
        and prof.get("enable_thinking") is False
    ):
        p["thinking"] = {"type": "disabled"}
    if (
        account == "deepseek"
        and model in _DEEPSEEK_THINKING_OBJECT_MODELS
        and prof.get("enable_thinking") is False
    ):
        p["thinking"] = {"type": "disabled"}
    # TokenHub is provider-compatible but not parameter-uniform. Follow its official
    # per-model guides instead of assuming DashScope or Ark semantics.
    if account == "tencent" and prof.get("enable_thinking") is False:
        if model in _TOKENHUB_ENABLE_THINKING_MODELS:
            p["enable_thinking"] = False
        elif model in _TOKENHUB_THINKING_OBJECT_MODELS:
            p["thinking"] = {"type": "disabled"}
    # OpenAI (2026-11-12): strict about unknown fields (400 "Unrecognized request argument").
    # DashScope-only fields never leave for OpenAI; the GPT-5.x reasoning family additionally
    # rejects max_tokens / non-default temperature / logprobs and takes reasoning_effort instead.
    if account == "openai":
        for key in _DASHSCOPE_ONLY_FIELDS:
            p.pop(key, None)
        if model in _OPENAI_REASONING_MODELS:
            if "max_tokens" in p:
                p["max_completion_tokens"] = p.pop("max_tokens")
            for key in ("temperature", "top_p", "seed", "logprobs", "top_logprobs"):
                p.pop(key, None)
            if prof.get("enable_thinking") is False:
                p["reasoning_effort"] = "none"
        elif "seed" in prof:
            p.setdefault("seed", prof["seed"])
    # Anthropic: the Messages translation (common.llm_anthropic) drops every OpenAI/DashScope
    # field it cannot honour; thinking-off is decided from the slot profile in `_post_anthropic`.
    if account == "anthropic":
        for key in _DASHSCOPE_ONLY_FIELDS:
            p.pop(key, None)
    # TokenHub constraints last: they are hard provider requirements, so they must
    # win over both the caller's payload and the slot profile (violating them is a
    # guaranteed 400 / empty response, not a quality trade-off).
    if account == "tencent":
        forced_temp = _TOKENHUB_FORCED_TEMPERATURE.get(model)
        if forced_temp is not None:
            p["temperature"] = forced_temp
        floor = _TOKENHUB_MIN_MAX_TOKENS.get(model)
        if floor is not None:
            current = p.get("max_tokens")
            if not isinstance(current, int) or current < floor:
                p["max_tokens"] = floor
    return p


# ── Layer 4 — outcome validation (highest-value: router was quality-blind, any 200
# accepted → empty/garbage reached users with no fallback). Validate per-slot; on
# failure fall to the next chain entry.
_MIN_TEXT_LEN = 8  # INSIGHTS/REVIEW floor — shorter than this = likely garbage/refusal


def _extract_content(body_json: Dict[str, Any]) -> str:
    """Pull assistant content from an OpenAI-compatible response, defensively."""
    try:
        msg = (body_json.get("choices") or [{}])[0].get("message") or {}
        return (msg.get("content") or "").strip()
    except Exception:
        return ""


def _extract_upstream_error(body_json: Dict[str, Any]) -> Optional[str]:
    """Return a compact error label from an OpenAI-shaped response body.

    Some compatible gateways have been observed returning HTTP 200 with an
    ``error`` object.  A status-only success check would otherwise turn that
    protocol error into an empty assistant answer and retry it on every call.
    """
    error = (body_json or {}).get("error")
    if not error:
        return None
    if isinstance(error, dict):
        label = error.get("code") or error.get("type") or "error_body"
    else:
        label = "error_body"
    safe = "".join(ch for ch in str(label) if ch.isalnum() or ch in "._-")
    return (safe or "error_body")[:80]


def _has_valid_tool_calls(requested_tools: bool, body_json: Dict[str, Any]) -> bool:
    """True iff the caller asked for tools AND the assistant answered with
    non-empty, well-formed ``tool_calls``.

    A function-calling answer legitimately has an EMPTY ``content`` (qwen3.8-flash
    returns ``{"content": "", "tool_calls": [{"function": {"name", "arguments"}}]}``).
    `_validate_output` only sees the text, so it used to judge that answer "empty"
    and fall back — 2026-10-06 prod: two HTTP 200 qwen answers rejected, chain
    exhausted, caller got a bare 500.

    "Well-formed" = every call has a non-blank function name and ``arguments`` that
    is a JSON object (or already a dict). Anything weaker would turn "accept tool
    answers" into "accept anything", so a malformed call still falls back.
    """
    if not requested_tools:
        return False
    try:
        msg = (body_json.get("choices") or [{}])[0].get("message") or {}
        calls = msg.get("tool_calls")
        if not isinstance(calls, list) or not calls:
            return False
        for call in calls:
            fn = call.get("function") if isinstance(call, dict) else None
            if not isinstance(fn, dict):
                return False
            name = fn.get("name")
            if not isinstance(name, str) or not name.strip():
                return False
            args = fn.get("arguments")
            if isinstance(args, dict):
                continue
            if not isinstance(args, str) or not isinstance(json.loads(args), dict):
                return False
        return True
    except Exception:  # noqa: BLE001 - malformed shape == not a valid tool call
        return False


def _validate_output(slot: SLOT, content: str) -> Optional[str]:
    """Return an invalidity reason (→ fall to next model) or None if the output is
    acceptable for this slot. Cheap, deterministic — the free half of a FrugalGPT
    cascade (reject garbage + retry, no expensive judge)."""
    if slot is SLOT.DECISION:
        # 读概率决策的产物是 top_logprobs, 不是正文: 首 token 可能是换行(正文为空)
        # 而选项字母仍在 top-5 里。正文判据在这里会把好答案判成 "empty" 并切去慢的
        # 下一跳。⇒ 契约由调用方的 `body_validator` 在完整响应上判。
        return None
    if not content or not content.strip():
        return "empty"
    if slot in (SLOT.CHART, SLOT.MAPPER):
        s = content.strip()
        if s.startswith("```"):  # strip markdown fences some models add
            s = s.strip("`")
            if s[:4].lower() == "json":
                s = s[4:]
        s = s.strip()
        try:
            json.loads(s)
        except Exception:
            return "bad_json"
    elif slot in (SLOT.INSIGHTS, SLOT.REVIEW):
        if len(content.strip()) < _MIN_TEXT_LEN:
            return "too_short"
    return None


def _provider_config(account: str) -> Tuple[str, str]:
    """Return (base_url, api_key) for a provider account."""
    if account == _AURORA_ACCOUNT:
        endpoint = os.getenv("LLM_LOCAL_AURORA_27B_BASE_URL", "").strip().rstrip("/")
        # Never reuse the F006 persona gateway, chart endpoint or a public destination.
        if endpoint == "http://127.0.0.1:11441/v1" and _aurora_chart_direct_route():
            return endpoint, os.getenv("LLM_LOCAL_AURORA_27B_API_KEY", "").strip()
        return "", ""
    if account == _AURORA_CHART_PAIR[0]:
        endpoint = os.getenv("LLM_AURORA_CHART_BASE_URL", "").strip().rstrip("/")
        token = os.getenv("LLM_AURORA_CHART_TOKEN", "").strip()
        # Pin the only destination so an incorrect setting cannot use F006,
        # another loopback service, or a public endpoint.
        if endpoint == "http://127.0.0.1:11440/v1" and token and _aurora_chart_direct_route():
            return endpoint, token
        return "", ""
    mapping = {
        # aliyun_c (May 14 2026): 3rd Aliyun bailian account — brand-new free
        # quota intact (1M/SKU per Steve console screenshot). Sits at chain
        # HEAD so its fresh quota consumes first, preserving aliyun_b/a balances.
        # aliyun_a_deepseek (May 13 2026): same endpoint + key as aliyun_a, but
        # SLOT_MODELS routes DeepSeek-class SKUs (deepseek-v4-pro) here. DashScope
        # compatible-mode hosts those models with their own free-quota pool
        # (~999K intact on Steve's screenshot 2026-05-13) — independent of the
        # qwen-* quota that the `aliyun_a` slot consumes. After #580 Option 2
        # this is now the SOLE DeepSeek-class entry in the chain.
        #
        # 🔴 2026-10-07: "aistore" / "deepseek" / "zhipu" 三个映射**删除**(Steve 复审裁定
        #    「清掉死通道, 大模型后备只留我们自己的阿里云账号」; 读数 401 / 401 / 429,
        #    见 `_REGISTRY_AUDIT_DATE`)。删映射是第二道闸: 即使有人只把条目加回
        #    `_SAFE_MODELS`, 没有 base_url+key 的账号在 call_chain 里也只会落进
        #    `empty_api_key`, 不会真的发请求。环境里残留的 LLM_AISTORE_* /
        #    LLM_DEEPSEEK_* / LLM_ZHIPU_* 变量因此不再被读取(由
        #    test_llm_router_registry.py::test_removed_channel_cannot_be_revived_by_env_alone 钉住)。
        #    ⚠️ smartbi/config.py 里还有 kb_chat_provider="deepseek" 等 4 个字段, 2026-10-07
        #       `git grep kb_chat_` 只命中定义本身、无任何读取方 —— 死配置, 不在本次范围。
        #
        # 2026-11-03 本地兜底: 加拿大 Mac mini 上的 ollama, 经 47 本机回环 11437 的反向隧道,
        # 前面是 bearer 鉴权代理(只放行 qwen3:8b)。⛔ key 只读 LLM_LOCAL_CANADA_API_KEY,
        # 不 fallback 到任何别的 key(同 aistore/deepseek 纪律)。没配 ⇒ empty_api_key, 不发请求。
        # 2026-11-12 (LLM-PROVIDER-SWITCH): 两家付费主力。⛔ key 只读各自的 LLM_* 变量, 不 fallback 到
        # OPENAI_API_KEY / ANTHROPIC_API_KEY 这类通用名 —— 机器上残留的评测 key 不能被生产进程顺手捡走
        # (评测项目可能开了数据共享)。没配 ⇒ empty_api_key, 不发请求。
        # anthropic 的 base_url 不带 /v1: 适配层拼 `/v1/messages`(见 `_post_anthropic`)。
        "openai": (
            os.getenv("LLM_OPENAI_BASE_URL", "https://api.openai.com/v1"),
            os.getenv("LLM_OPENAI_API_KEY", ""),
        ),
        "anthropic": (
            os.getenv("LLM_ANTHROPIC_BASE_URL", "https://api.anthropic.com"),
            os.getenv("LLM_ANTHROPIC_API_KEY", ""),
        ),
        "local_canada": (
            os.getenv("LLM_LOCAL_CANADA_BASE_URL", "http://127.0.0.1:11437/v1"),
            os.getenv("LLM_LOCAL_CANADA_API_KEY", ""),
        ),
        # aliyun_a 的视觉分身 —— 服务 vl 和 warehouse_vl 两个视觉槽。
        # ⚠️ 逻辑账号名刻意带 `_vl` 后缀而不是直接复用 `aliyun_a`:
        #    `aliyun_a` 这个名字在本文件的历史里有**退役结论**挂着
        #    (test_flash_quota_pair_retired_from_b_and_c_survives_only_on_a 断言
        #     ("aliyun_a","qwen3.7-flash") 不在 _SAFE_MODELS / _MINIMAL_SAFE_SET)。
        #    那条结论说的是**文本链**上的它(2026-08-13 探针 403), 与今天带图 200
        #    是两件事。用独立的逻辑名, 两个结论各自成立、互不推翻。
        "aliyun_a_vl": (
            os.getenv("LLM_ALIYUN_A_BASE_URL",
                      "https://dashscope.aliyuncs.com/compatible-mode/v1"),
            os.getenv("LLM_ALIYUN_A_API_KEY", ""),
        ),
        # 2026-11-25 (B467): C 账号恢复(11-03 欠费已解除), 写法与 A 相同, 各算各的免费额度。
        # LLM_ALIYUN_C_API_KEY 没配 ⇒ empty_api_key, 跳过不报错。B 账号映射已删, 环境里残留的 B 变量不再读取。
        "aliyun_c_vl": (
            os.getenv("LLM_ALIYUN_C_BASE_URL",
                      "https://dashscope.aliyuncs.com/compatible-mode/v1"),
            os.getenv("LLM_ALIYUN_C_API_KEY", ""),
        ),
        # 2026-11-30 (AI-DECISION-HOTFIX-1130): B 恢复。只服务决策槽白名单里的型号(`DECISION_ALIYUN_ALLOWLIST`)
        # 与 B 工作空间决策模型; key 没配 ⇒ empty_api_key, 跳过不报错。
        "aliyun_b_vl": (
            os.getenv("LLM_ALIYUN_B_BASE_URL",
                      "https://dashscope.aliyuncs.com/compatible-mode/v1"),
            os.getenv("LLM_ALIYUN_B_API_KEY", ""),
        ),
        # ark (Volcengine 火山方舟, 2026-07-30): OpenAI-compatible, ~36 ACTIVE text
        # models each holding an untouched 500k free inference grant — a provider
        # fully independent of both DashScope and TokenHub.
        #
        # ⛔ Billing premise is DIFFERENT from tencent and must be restated here,
        # because getting it wrong is exactly the silent-billing failure this whole
        # registry exists to prevent: Ark bills post-paid after the free grant
        # UNLESS 安心体验模式 is on, in which case (per the official rule) 「仅消耗
        # 免费额度，超出免费额度时服务将自动暂停，不会产生额外费用」. Steve confirmed
        # it is ON for this account on 2026-07-30 — that confirmation, not the
        # console's per-model badge, is what makes these entries admissible.
        # If it is ever switched off, every ark entry must leave the chains.
        #
        # 🔴 Model ids MUST come from GET /api/v3/models, never from the console's
        # display name: `doubao-seed-1.6` returns 404
        # InvalidEndpointOrModel.NotFound while the callable id is
        # `doubao-seed-1-6-251015`. Same trap as TokenHub's deepseek-v4-pro vs
        # deepseek-v4-pro-202606. The list also carries a `status` field
        # (Shutdown / Retiring / active) — prefer active, Retiring is a countdown.
    }
    return mapping.get(account, ("", ""))


# Chain order — allowlisted providers, with owner-approved paid entries.
#
# ⚠️ 2026-09-15 订正: 这里原本写 `aliyun_c → aliyun_b → aliyun_a → tencent →
# zhipu (→ aliyun_a_deepseek)`, 而上面那张 mapping 里**这些账号一个都不在了**
# (通用文本只剩 aistore / deepseek / zhipu; aliyun 仅以 `aliyun_c_vl` 的形式
# 回来服务 VL 一个槽)。⛔ 不要照那句已经作废的话推理链的形状 ——
# **唯一权威是 `_build_chain(slot)` 的实际输出**, 想知道链长什么样就跑它一次。
#
# 今天的通用文本链(2026-10-07 清理后, 由 tests/golden/llm_router_chains.txt 冻结):
#   aliyun_c_vl → aliyun_a_vl → aliyun_b_vl (均为 qwen3.8-flash, 全部来自 _TEXT_TAIL)
#   三个都不可用 ⇒ LLMChainExhausted, 逐条列原因; ⛔ 没有任何非阿里云后备。
# VL 槽: 同上三账号 c → a → b(见 _SLOT_POOLS[SLOT.VL] 处的说明)。
# (2026-09-15 时的文本链是 aistore → deepseek → zhipu, 存档。)
#
# Each provider's 403/AllocationQuota.FreeTierOnly + 429 triggers fallback
# per `_is_quota_exhausted`. After a full cascade exhausts the chain raises
# RuntimeError; callers handle this (e.g., agent_orchestrator returns a
# degraded response).
#
# History:
#   - May 9 2026 (free-first re-order, PR #215): chain ordered free → paid
#     to avoid the $19.49/12-day DeepSeek-official cost incident.
#   - May 13 2026 (PR #577 + #578): mid-month SKU refresh after prod incident
#     "All providers exhausted for chat". Added `aliyun_a_deepseek` 5th entry
#     routing deepseek-v4-pro via DashScope free quota.
#   - May 13 2026 (#580 Option 2): dropped deepseek-official 5th slot since
#     `aliyun_a_deepseek` already covers DeepSeek-class quality on free tier
#     and deepseek-official balance is 0 anyway.
#   - May 14 2026: added aliyun_c at chain HEAD — 3rd Aliyun
#     bailian account, brand-new free quota. Probe 12/13 candidate SKUs 200
#     OK (qwen3-vl-plus-2025-05-07 404 NOSKU on new accounts, deprecated;
#     replaced with the 2025-12-19 SKU used by aliyun_a/b).
#   - June 1 2026 (this commit): added `tencent` (TokenHub 90-day free trial)
#     in the deep _TEXT_TAIL between aliyun + zhipu, and deepseek-v4-pro to the
#     REASONING head (free on tencent, NOT free on aliyun). See top-of-file note.
#
# Re-audit recommended ~every 2 weeks or whenever "All providers exhausted"
# log line reappears (per `tests/qa-llm-quota/audit-matrix.md` cadence note).
DEFAULT_CHAIN: List[str] = [
    # 2026-10-07: 只剩阿里云三个逻辑账号(Steve 复审裁定, 见 `_REGISTRY_AUDIT_DATE`)。
    # 下面 08-15 的注释是上一次收敛时写的, 存档。
    # 2026-08-15: 收敛到三个账号(owner 裁定「暂时限制用 ai store 和
    # deepseek 还有 zhipu, 后面我有要求的时候我们再说」)。
    # ⛔ 删的是**条目**不是**机制**: DashScope 的 enable_thinking 双开关、
    #    _TOKENHUB_* 四个常量、_ARK_DISABLE_THINKING、三个 _*_ONLY 集合
    #    全部留着 —— 它们在 _apply_slot_params 里每次调用都过, 删了不省
    #    什么, 而**删机制的账是在重新要用的时候才结的**: #580 删 deepseek
    #    时注释写「entire removal was 1 file」, 这次加回来才发现少了
    #    thinking 注入那一半, 差点 DOA。
    # 2026-11-12: OpenAI / Anthropic 只在可选启用时出现在链上(见 `_PAID_ACCOUNTS`)。
    # 2026-11-25 (B467): B 停用, C 恢复。
    "aliyun_a_vl", "aliyun_c_vl", "anthropic", "openai",
    # 2026-11-03: 自有机器上的本地模型兜底(Steve 裁定), 见 `_TEXT_TAIL`。
    "local_canada", _AURORA_CHART_PAIR[0],
]


# ── 本地一跳的并发上限 (2026-11-12): mini 只有一台, ollama 对 qwen3:8b 实际是串行的 ──────────
# 47 上实测并发 4 个 CHAT: 墙钟 2.05s, 逐个 0.52 / 1.01 / 1.52 / 2.05s —— 第 N 个多等 N×0.5s 排队。
# 每个 worker 按账号和模型限流。关闭阿里云时，两个节点各限 1 路 27B 流式 INSIGHTS。
# CHAT 仍可发到 Canada，但 Ollama NUM_PARALLEL=1，可能排在流后耗尽自己的 15s 预算。
#   占满时**不排队**, 直接记 `local_busy` 换下一跳(阿里云)。不记熔断: 忙不是故障。
# 单次尝试另有上限 `LLM_LOCAL_ATTEMPT_TIMEOUT_S`(默认 8s; 实测最慢 1.33s): mini 卡住时不把整条链的预算吃光。
_LOCAL_ACCOUNT = "local_canada"
_LOCAL_MAX_INFLIGHT = max(1, int((os.getenv("LLM_LOCAL_MAX_INFLIGHT") or "1").strip() or 1))
_LOCAL_ATTEMPT_TIMEOUT_S = float((os.getenv("LLM_LOCAL_ATTEMPT_TIMEOUT_S") or "8").strip() or 8)
_LOCAL_27B_MAX_ELAPSED_S = float((os.getenv("LLM_LOCAL_27B_MAX_ELAPSED_S") or "12").strip() or 12)
_LOCAL_27B_ATTEMPT_TIMEOUT_S = 4.0
_CHAT_27B_WINDOW_S = 5.0
_local_inflight: Dict[Tuple[str, str], int] = {}
_LOCAL_DEADLINE_HEADER = "X-Cretas-Deadline-Ms"  # 与 docs/ops/local-llm-canada-mini/proxy.py 的 DEADLINE_HEADER 同名


def _local_deadline_ms(request_timeout: float) -> int:
    return max(1, int((request_timeout - min(0.5, request_timeout * 0.1)) * 1000))


_LOCAL_BUSY_HEADER = "X-Cretas-Slot"  # 与代理的 BUSY_HEADER 同名
_local_busy_streak: Dict[str, Tuple[int, float, float]] = {}  # 段内个数, 段内第一个的时间, 最近一个的时间


def _proxy_says_busy(status_code: int, body_text: str, headers: Any = None) -> bool:
    """mini 代理的「没轮到槽」: 503 + 头 X-Cretas-Slot: busy + {"error": "local_busy"}。别的 503 (model_warming) 不算。"""
    if status_code != 503 or (headers or {}).get(_LOCAL_BUSY_HEADER) != "busy":
        return False
    try:
        return json.loads(body_text).get("error") == "local_busy"
    except (ValueError, AttributeError):
        return False


def _local_busy_is_stuck(cb_key: str) -> bool:
    """「没轮到」什么时候算故障: 按时间判, 不按次数判 (复审 r3 P1)。

    一阵正常排队 (同一秒进来十个, 8B 6 秒只做得完三个) 会在最后一次成功之后一口气回七八个「没轮到」,
    按次数数的话第 3 个起就记熔断, 60 秒全员走按钮。所以要两样都满足才记: 从上一次成功之后的第一个
    「没轮到」算起已经过了 LLM_LOCAL_BUSY_STUCK_AFTER_S (默认 15 秒, 约等于两个排队时间), 并且这段里
    已经有 LLM_LOCAL_BUSY_STREAK 个 (默认 3)。槽被占死 (挂住的流) 时这段时间里没有任何成功; 一阵排队则
    刚刚才成功过 (成功会清掉这一段)。两个「没轮到」之间隔了 LLM_LOCAL_BUSY_STREAK_WINDOW_S (默认 120 秒)
    以上就当新的一段重新算。
    """
    limit = max(1, int(_positive_seconds("LLM_LOCAL_BUSY_STREAK", 3)))
    stuck_after = _positive_seconds("LLM_LOCAL_BUSY_STUCK_AFTER_S", 15.0)
    window = _positive_seconds("LLM_LOCAL_BUSY_STREAK_WINDOW_S", 120.0)
    now = time.monotonic()
    with _local_lock:
        count, first, last = _local_busy_streak.get(cb_key, (0, now, now))
        if now - last > window:
            count, first = 0, now
        _local_busy_streak[cb_key] = (count + 1, first, now)
        return count + 1 >= limit and now - first >= stuck_after


def _local_busy_clear(cb_key: str) -> None:
    with _local_lock:
        _local_busy_streak.pop(cb_key, None)
_INSIGHTS_STREAM_GATE = "insights-stream"


def _positive_seconds(key: str, default: float) -> float:
    try:
        value = float(os.getenv(key, default))
    except ValueError:
        return default
    return value if 0 < value < float("inf") else default


def _insights_stream_hop(default: Optional[float] = None) -> float:
    # Canada proxy: 29.4s to first content at ~3k tokens, before queueing.
    return _positive_seconds("LLM_LOCAL_27B_INSIGHTS_STREAM_TIMEOUT_S", default or 90.0)


def _insights_stream_total() -> float:
    return _positive_seconds("LLM_LOCAL_27B_INSIGHTS_STREAM_TOTAL_S", 240.0)


def text_analysis_timeout(default: float) -> float:
    # Canada took 105s end to end for 1,797 generated tokens. Keep room
    # for the rest of the request inside the mobile client's 120s timeout.
    if not _requires_27b(SLOT.INSIGHTS):
        return default
    return 110.0


def insights_stream_timeout(default: float) -> float:
    if not _requires_27b(SLOT.INSIGHTS):
        return default
    return min(_local_27b_attempt_budget(SLOT.INSIGHTS, 0, stream=True), _insights_stream_total())


def _local_chain_limit(slot: SLOT, *, stream=False, explicit_timeout=False) -> float:
    if slot is not SLOT.INSIGHTS:
        return 26.0
    if stream:
        return _positive_seconds("LLM_LOCAL_27B_INSIGHTS_STREAM_CHAIN_TIMEOUT_S", 90.0)
    if explicit_timeout:
        return _positive_seconds("LLM_LOCAL_27B_INSIGHTS_CHAIN_TIMEOUT_S", 115.0)
    # Preserve the original fallback window for shorter overrides.
    return max(26.0, _positive_seconds("LLM_LOCAL_27B_INSIGHTS_TIMEOUT_S", 40.0))


def _local_27b_attempt_budget(
    slot: SLOT, chain_elapsed: float, *, stream: bool = False, explicit_timeout: bool = False,
    first_content_timeout: Optional[float] = None,
) -> float:
    if _requires_27b(slot):
        chain = _local_chain_limit(slot, stream=stream, explicit_timeout=explicit_timeout)
        if slot is not SLOT.INSIGHTS:
            hop = _positive_seconds("LLM_LOCAL_27B_CHAT_TIMEOUT_S", 15.0)
        elif stream:
            hop = _insights_stream_hop(first_content_timeout)
        elif explicit_timeout:
            hop = _positive_seconds("LLM_LOCAL_27B_INSIGHTS_MAX_HOP_S", 110.0)
        else:
            hop = _positive_seconds("LLM_LOCAL_27B_INSIGHTS_TIMEOUT_S", 40.0)
        return max(0.0, min(hop, chain - chain_elapsed))
    if slot is SLOT.INSIGHTS:
        # Not interactive: callers allow 30-60s per hop. Same cap as the 8B hop, no late skip.
        return _LOCAL_ATTEMPT_TIMEOUT_S
    if chain_elapsed > _LOCAL_27B_MAX_ELAPSED_S:
        return 0.0
    if slot is SLOT.CHAT:
        # Give 27B at most the portion of the first five seconds still available.
        return max(0.0, min(_LOCAL_27B_ATTEMPT_TIMEOUT_S, _CHAT_27B_WINDOW_S - chain_elapsed))
    return _LOCAL_27B_ATTEMPT_TIMEOUT_S


_LOCAL_QUEUE_SECONDS = 20.0
_LOCAL_WAITERS: Dict[Tuple[str, str], list] = {}


def local_27b_has_waiters() -> bool:
    # Only queued 27B requests get tickets. Treat every waiter as higher priority
    # than a new scheduled report, including waiters on the alternate node.
    with _local_lock:
        return any(_LOCAL_WAITERS.values())


def _wake_local(account: str) -> None:
    # Aurora also has an account-wide cap. A release on either key may
    # unblock the other. Each waiter belongs to its own request loop.
    for (owner, _), queue in _LOCAL_WAITERS.items():
        if owner == account and queue:
            loop, ready = queue[0]
            if not loop.is_closed():
                loop.call_soon_threadsafe(ready.set)


async def _local_acquire(pair: Tuple[str, str], *, wait: float, cb_key: str) -> bool:
    if wait <= 0:
        return _local_try_acquire(pair)
    loop = asyncio.get_running_loop()
    start = loop.time()
    ticket = (loop, asyncio.Event())

    def log(action):
        logger.info("[llm_router] %s %s/%s wait_ms=%d", action, *pair,
                    round((loop.time() - start) * 1000))

    with _local_lock:
        if _local_try_acquire(pair):
            return True
        if pair[0] == _AURORA_ACCOUNT and (_aurora_quiet_hours() or not _f006_lease_is_idle()):
            return False
        queue = _LOCAL_WAITERS.setdefault(pair, [])
        if len(queue) >= 3:
            log("queue-full")
            return False
        queue.append(ticket)
        log("enqueue")

    try:
        async with asyncio.timeout_at(start + wait):
            while True:
                await ticket[1].wait()
                with _local_lock:
                    ticket[1].clear()
                    if loop.time() >= start + wait:
                        break
                    if queue[0] != ticket:
                        continue
                    if _cb_should_skip(cb_key) or _quota_should_skip("/".join(cb_key.split("/")[:2])):
                        log("dequeue-skip")
                        return False
                    if _local_try_acquire(pair, ticket):
                        log("dequeue")
                        return True
    except asyncio.TimeoutError:
        pass
    finally:
        with _local_lock:
            queue.remove(ticket)
            if not queue:
                del _LOCAL_WAITERS[pair]
            _wake_local(pair[0])
    log("queue-timeout")
    return False


def _local_try_acquire(pair: Tuple[str, str], ticket=None) -> bool:
    with _local_lock:
        if _LOCAL_WAITERS.get(pair) and _LOCAL_WAITERS[pair][0] != ticket:
            return False
        if pair[0] == _AURORA_ACCOUNT:
            if _aurora_quiet_hours() or not _f006_lease_is_idle():
                return False
            active = sum(n for (a, _), n in _local_inflight.items() if a == _AURORA_ACCOUNT)
            if active >= _AURORA_MAX_INFLIGHT:
                return False
        if pair[1] == _INSIGHTS_STREAM_GATE:
            if pair in _local_inflight:
                return False
        elif pair[0] != _AURORA_ACCOUNT and _local_inflight.get(pair, 0) >= _LOCAL_MAX_INFLIGHT:
            return False
        _local_inflight[pair] = _local_inflight.get(pair, 0) + 1
        return True


def _local_release(pair: Tuple[str, str]) -> None:
    with _local_lock:
        count = _local_inflight.get(pair, 0)
        if count <= 1:
            _local_inflight.pop(pair, None)
        else:
            _local_inflight[pair] = count - 1
        _wake_local(pair[0])


#: 经 ``LLM_EGRESS_PROXY`` 出境的账号(2026-11-12: prod 在国内, 直连这两家 403 / 超时)。
#: 其它账号(local_canada / 停用的阿里云)照旧直连 —— 本地隧道不能再绕一圈代理。
_EGRESS_PROXY_ACCOUNTS: frozenset = frozenset({"openai", "anthropic"})


def _client_for(account: str) -> Any:
    """该账号用哪个共享客户端: 付费两家且配了代理 → 代理客户端; 否则普通共享客户端。"""
    if account in _EGRESS_PROXY_ACCOUNTS and egress_proxy_url():
        return get_llm_proxied_http_client()
    return get_llm_http_client()


def _aurora_chart_direct_route() -> bool:
    # The shared redacting client reads proxy settings at process startup.
    # Check the same environment before allowing a loopback bearer request.
    proxies = getproxies()
    bypass = {host.strip() for host in proxies.get("no", "").split(",")}
    return not (proxies.get("http") or proxies.get("all")) or bool(bypass & {"*", "127.0.0.1"})


def _auth_headers(account: str, api_key: str) -> Dict[str, str]:
    """Per-provider auth headers. Anthropic uses ``x-api-key`` + a version header; OpenAI may pin a
    project (``LLM_OPENAI_PROJECT_ID``) so usage lands on the non-data-sharing paid project."""
    if account == "anthropic":
        from common.llm_anthropic import ANTHROPIC_VERSION
        return {"x-api-key": api_key, "anthropic-version": ANTHROPIC_VERSION,
                "Content-Type": "application/json"}
    headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
    if account == "openai":
        project = (os.getenv("LLM_OPENAI_PROJECT_ID") or "").strip()
        if project:
            headers["OpenAI-Project"] = project
    return headers


def _is_quota_exhausted(status_code: int, body_text: str) -> bool:
    """Detect a FREE-GRANT exhaustion (→ long 6h quota-skip until monthly reset).

    A generic 429 is a transient burst rate-limit and must keep the short circuit-
    breaker cooldown. Volcengine Ark also uses 429 for ``SetLimitExceeded`` though:
    that response explicitly says the account's configured inference allowance was
    reached and the model service was paused. Re-probing a paused model every minute
    only burns latency, so that one exact provider code belongs in the persistent
    quota-skip path while ordinary 429 responses do not. Zhipu (added 2026-08-09)
    signals the same free-grant exhaustion with 429 + a Chinese "余额不足" body or
    ``"code":"1113"``, with no ``SetLimitExceeded`` substring — matched separately
    below since the string signature is provider-specific, not the 429 status alone.
    """
    lowered_body = body_text.lower()
    # Compatible gateways may wrap an upstream quota failure in HTTP 200.
    # Match only explicit quota/balance signatures; a generic 200 error body
    # remains a short circuit-breaker failure rather than a long quota skip.
    if status_code in (200, 402, 403, 429) and (
        "allocationquota" in lowered_body
        or "free_quota_exhausted" in lowered_body
        or "insufficient balance" in lowered_body
        or "余额不足" in body_text
    ):
        return True
    if status_code == 429 and "setlimitexceeded" in lowered_body:
        return True
    # 2026-11-12 付费两家的「钱/上限用完」: 不会自愈, 走长跳过而不是 60s 熔断空转。
    #   OpenAI: 429 + "insufficient_quota"(账号余额 / 项目月上限)。普通 429 rate_limit 不命中。
    #   Anthropic: 400 + "credit balance is too low"; 工作区月上限是 400/429 + "usage limit"。
    if status_code == 429 and "insufficient_quota" in lowered_body:
        return True
    if status_code in (400, 429) and (
        "credit balance is too low" in lowered_body
        or "api usage limit" in lowered_body
    ):
        return True
    # Zhipu: 余额耗尽用 429 + 中文报文 + code 1113, 不含 SetLimitExceeded。
    # 2026-08-09 实测 glm-4.6v。结构上等同额度耗尽($0 且不会自愈), 分到
    # 短熔断只会每 60s 空转重试一次。
    # 两个特征命中任意一个即可(OR, 不是 AND) —— 真实响应可能只带其中一个,
    # 要求同时命中会让它重新掉回 60s 空转循环, 正是本改动要消除的东西。
    # 普通 429 突发限流两个都不命中, 故不受影响, 见
    # test_plain_429_rate_limit_is_still_transient。
    if status_code == 429 and ("余额不足" in body_text or '"code":"1113"' in body_text):
        return True
    if status_code == 403:
        if "freetieronly" in lowered_body or "allocationquota" in lowered_body:
            return True
        try:
            error = json.loads(body_text)
        except ValueError:
            return False
        if not isinstance(error, dict):
            return False
        nested = error.get("error")
        return error.get("code") == "insufficient_quota" or (
            isinstance(nested, dict) and nested.get("code") == "insufficient_quota"
        )
    if status_code == 402 and (
        "insufficient balance" in lowered_body
        or "free_quota_exhausted" in lowered_body
        or ("free trial quota" in lowered_body and "exhaust" in lowered_body)
        or "401008" in lowered_body
    ):
        # DeepSeek-official balance-0 returns 402 with body "Insufficient
        # Balance". Tencent TokenHub returns 402 with body "endpoint is
        # inactive: FREE_QUOTA_EXHAUSTED" once its 90-day free trial is
        # consumed (probe 2026-06-30: deepseek-v4-pro/flash, glm-5.1,
        # qwen3.5-flash all 402). Both are structurally identical to other
        # quota exhaustion ($0, free trial stopped) — classify as quota so the
        # caller (a) marks the (account,model) quota-skip cache for QUOTA_SKIP_TTL
        # instead of re-probing every request, and (b) logs WARNING not ERROR.
        return True
    return False


def _normalize_payload_for_provider(payload: Dict[str, Any], account: str) -> Dict[str, Any]:
    """Adjust payload per provider's accepted schema.

    Currently a passthrough. The earlier DeepSeek-official
    `thinking.type=disabled` injection was removed from **this** function when
    deepseek-official was dropped from the chain (#580 Option 2).

    ⛔ 「passthrough」只说明**这一个函数**不改 payload，⛔ 不代表「没有 provider
       需要翻译」。thinking 语义的翻译在 `_apply_slot_params` 里（aistore /
       zhipu / ark 用 `thinking` 对象，tencent 按模型分两种，aliyun 用
       DashScope 的 `enable_thinking`）。

    ⚠️ 2026-08-15 订正：本段原文写「all 4 chain providers (aliyun_b /
       aliyun_a / zhipu / aliyun_a_deepseek)」。`DEFAULT_CHAIN` 实际是 **7**
       个账号 —— 漏掉的 `aistore` / `tencent` **恰恰是唯二需要翻译的那两个**，
       而 `aliyun_c` 也没列。
       它没造成缺陷（翻译代码在 `_apply_slot_params`，是对的），但它造成过
       一次**错误诊断**：照这段过期描述断言「aistore 不在任何 thinking 翻译表
       里」，而它在 `_AISTORE_THINKING_OBJECT_MODELS` 里。
       ⇒ 判据：**账号清单只有 `DEFAULT_CHAIN` 一个来源**，⛔ 不在 docstring
          里另抄一份（形态 D：两份必漂，漂了就拿来当证据）。
    """
    p = {**payload}
    if account in ("openai", "anthropic"):
        # DashScope 的「前缀续写」(assistant 消息带 partial=True, DECISION 细选用「答案：」) ——
        # OpenAI 不认 partial 字段, Claude 5 拒绝 assistant 预填(400)。⇒ 去掉; 选项字母靠提示词约束。
        msgs = p.get("messages")
        if isinstance(msgs, list) and any(isinstance(m, dict) and m.get("partial") for m in msgs):
            p["messages"] = [m for m in msgs if not (isinstance(m, dict) and m.get("partial"))]
    return p


_BUDGET_AWARE_FAST_SLOTS = frozenset({
    SLOT.CHAT, SLOT.SIMPLE_TEXT, SLOT.CHART, SLOT.MAPPER, SLOT.DECISION,
})
_FAST_SLOT_RESERVE_RATIO = 0.40
_FAST_SLOT_RESERVE_CAP_SECONDS = 1.0
_MIN_ATTEMPT_TIMEOUT_SECONDS = 0.05


def _f006_lease_is_idle() -> bool:
    """Read the same host lease as the F006 worker without taking a write lock."""
    lease = Path(tempfile.gettempdir()) / "cretas-f006-mini-pilot" / "inflight.sqlite"
    try:
        try:
            info = lease.stat()
        except FileNotFoundError:
            # Verify the kernel's lock view is available even before the first F006 request.
            Path("/proc/locks").read_text(encoding="ascii")
            return True
        identity = (os.major(info.st_dev), os.minor(info.st_dev), info.st_ino)
        for row in Path("/proc/locks").read_text(encoding="ascii").splitlines():
            fields = row.replace(" -> ", " ").split()
            major, minor, inode = fields[5].split(":")
            if (int(major, 16), int(minor, 16), int(inode)) == identity:
                return False
    except (OSError, ValueError, IndexError):
        return False
    return True


class _F006ChartPriority(Exception):
    pass


async def _post_while_f006_idle(client, url, *, headers, payload, timeout):
    if not _f006_lease_is_idle():
        raise _F006ChartPriority
    request = asyncio.create_task(client.post(url, headers=headers, json=payload, timeout=httpx.Timeout(timeout)))
    try:
        while not (await asyncio.wait((request,), timeout=0.2))[0]:
            if not _f006_lease_is_idle():
                raise _F006ChartPriority
        if not _f006_lease_is_idle():
            raise _F006ChartPriority
        return await request
    finally:
        if not request.done():
            request.cancel()
        await asyncio.gather(request, return_exceptions=True)


def _has_callable_fallback(
    slot: SLOT,
    slot_chain: List[Tuple[str, str]],
    start_index: int,
) -> bool:
    """Whether a later candidate can pass every local pre-request gate."""
    for account, model in slot_chain[start_index:]:
        if (
            model
            and _slot_refuse_reason(slot, account, model) is None
            and not _cb_should_skip(f"{account}/{model}")
            and not _quota_should_skip(f"{account}/{model}")
            and bool(_provider_config(account)[1])
        ):
            return True
    return False


def _budgeted_attempt_timeout(
    slot: SLOT,
    per_provider_timeout: float,
    remaining: Optional[float],
    *,
    has_callable_fallback: bool,
) -> float:
    """Reserve part of an interactive deadline for a later healthy candidate."""
    if remaining is None:
        return per_provider_timeout
    usable = max(_MIN_ATTEMPT_TIMEOUT_SECONDS, remaining)
    if slot not in _BUDGET_AWARE_FAST_SLOTS or not has_callable_fallback:
        return min(per_provider_timeout, usable)
    reserve = min(
        _FAST_SLOT_RESERVE_CAP_SECONDS,
        usable * _FAST_SLOT_RESERVE_RATIO,
    )
    return min(
        per_provider_timeout,
        max(_MIN_ATTEMPT_TIMEOUT_SECONDS, usable - reserve),
    )


#: 已经为「key 是空的」告过警的账号 —— 每个进程每个账号只喊一次。
#: ⛔ 不是每次调用都喊: 那会在链上有一个空 key 时刷屏, 而刷屏的告警最终会被静音
#:    (形态 E: 完备性与存活是矛盾的)。
_EMPTY_KEY_WARNED: set = set()


def _note_empty_key(tag: str, account: str, errors: list) -> None:
    """在册账号的 key 是空的 —— 这是**配置错误**, ⛔ 不是「这条路今天不可用」。

    🔴 2026-08-16 实测: 这两行原本是 `logger.debug(...)` + 直接 `continue`,
    于是两件事同时发生:
      ① debug 级在生产上**看不见**
      ② **不进 `errors`** ⇒ 最终那句 "All providers exhausted for chat: "
         后面**什么都没有** —— 连"因为没 key"都不说
    结果是 `LLM_DEEPSEEK_API_KEY` 空了整整三周没人发现, 而它是 9-13 悬崖的
    唯一接班人。⇒ 静默是这个洞能活下来的**唯一原因**。

    ⚠️ 每账号只喊一次: 链上有一个空 key 时, 每次问答都会走到这里。
    """
    if account not in _EMPTY_KEY_WARNED:
        _EMPTY_KEY_WARNED.add(account)
        if account == _AURORA_CHART_PAIR[0]:
            logger.warning(
                "[%s] %s: LLM_AURORA_CHART_BASE_URL、LLM_AURORA_CHART_TOKEN 或回环代理豁免未就绪，跳过本跳",
                tag, account,
            )
        else:
            logger.warning(
                f"[{tag}] {account}: **API key 为空**, 该账号在链上但每次都会被跳过。"
                f" ⇒ 查它的环境变量是不是存在但值为空(`存在` 不等于 `有值`)。"
                f" 本进程内该账号只提示这一次。"
            )
    errors.append(f"{account}: empty_api_key")


def providers_ready(slot: SLOT = SLOT.CHAT) -> Optional[bool]:
    """这条链上**有没有一家 provider 配了非空 key**。

    <h3>为什么需要它 (2026-08-28)</h3>
    ``/health`` 原来只证明「这个进程活着」, 不证明「LLM 能用」。于是 CI 自建 runner
    (canada-mac-mini-2) 上出现了这一格: 服务在、三家 key 全空 ⇒
    ``/health`` 200 ⇒ Java 侧 ``PythonLLMClient.isAvailable()`` 判定「可用」⇒
    联网用例不跳过 ⇒ 每次调用拿到
    ``All providers exhausted: aistore/deepseek/zhipu: empty_api_key`` ⇒
    **整道 Java Gate 对所有 PR 变红**。

    形态: **量的不是想知道的那个数** —— 想知道「LLM 能不能用」,
    实际量的是「HTTP 服务应不应答」。

    ⛔ 不重新列一遍 key 的环境变量名 —— 那会变成第二份真相, 与
    :func:`_provider_config` 漂移。这里复用它。

    :returns:
        ``True``  至少一家有 key
        ``False`` 一家都没有 (LLM 确定不可用)
        ``None``  判不出来 —— **调用方必须 fail-open**, ⛔ 不要把「不知道」
                  当成「不可用」: 那会让线上 AI 功能在一次偶发异常里被整体关掉。
    """
    try:
        for account, _model in _build_chain(slot):
            _base_url, api_key = _provider_config(account)
            if api_key:
                return True
        return False
    except Exception as exc:                      # noqa: BLE001 - 判不出来就说不知道
        logger.warning(f"[llm_router] providers_ready 判定失败, 返回 None(未知): {exc}")
        return None


async def _post_anthropic(client: Any, slot: SLOT, model: str, base_url: str,
                          headers: Dict[str, str], req_payload: Dict[str, Any],
                          request_timeout: float) -> httpx.Response:
    """POST one chat-shaped request to Anthropic's Messages API and answer in chat-completion shape.

    Order matters for 数据主权: redact the chat-shaped payload FIRST (same choke point as every
    ``/chat/completions`` egress), then translate; post through the shared client (non-chat URL ⇒
    passthrough); translate the answer back and restore the egress tokens. A non-2xx answer is
    returned untouched so quota / error classification sees the provider's own body.
    """
    from common.llm_anthropic import to_chat_completion, to_messages_request
    from common.llm_client import restore_json

    redacted, tokens = await client.redact_chat_payload(req_payload)
    thinking_off = (_SLOT_PARAMS.get(slot) or {}).get("enable_thinking") is False
    body = to_messages_request(redacted, model, thinking_off_wanted=thinking_off)
    resp = await client.post(f"{base_url}/v1/messages", headers=headers, json=body,
                             timeout=httpx.Timeout(request_timeout))
    if not (200 <= resp.status_code < 300):
        return resp
    translated = restore_json(to_chat_completion(resp.json()), tokens)
    return httpx.Response(resp.status_code, json=translated, request=resp.request)


class LLMChainExhausted(RuntimeError):
    """Every candidate in the slot's chain failed or was rejected.

    A ``RuntimeError`` subclass with the SAME message as before, so every existing
    ``except RuntimeError`` caller is unaffected. The HTTP layer catches this
    specific type (not RuntimeError) to answer 503 instead of a bare 500 without
    also swallowing unrelated RuntimeErrors (bugs) as "providers unavailable".
    """

    def __init__(self, slot: str, errors: List[str]):
        self.slot = slot
        self.errors = list(errors)
        super().__init__(f"[llm_router] All providers exhausted for {slot}: {'; '.join(errors)}")

    @property
    def timed_out(self) -> bool:
        return any(error.endswith((": timeout", ": total_timeout", ": http 504")) for error in self.errors)


class LocalModelBusy(LLMChainExhausted):
    UNAVAILABLE = MESSAGES["local_unavailable"]

    def __init__(self, slot, errors, *, reason="local_busy"):
        super().__init__(slot, errors)
        self.reason = reason
        self.args = (self.message_for(None),)

    def message_for(self, locale):
        if self.reason == "local_unavailable":
            return failure_text("local_unavailable", locale)
        return failure_text("busy", locale)


def _exhausted(slot, errors, *, empty_chain=False):
    if _requires_27b(slot):
        if empty_chain:
            logger.warning("[local-result] slot=%s served_by=unavailable", slot.value)
            return LocalModelBusy(slot.value, errors, reason="local_unavailable")
        logger.warning("[local-result] slot=%s served_by=busy", slot.value)
        return LocalModelBusy(slot.value, errors)
    return LLMChainExhausted(slot.value, errors)


def _no_candidates_reason(slot: SLOT, chain: Optional[List[str]], tag: str) -> str:
    """链在**发出任何请求之前**就是空的时, 给出一条能读懂的原因并 ERROR 日志。

    🔴 2026-10-07 (aistore / deepseek / zhipu 清出注册表): 「没有后备」从理论状态
    变成了可能的真实状态 —— 槽池被清空、或调用方还拿着已删账号做 `chain=` 过滤
    (scripts/corpus_judge.py 的 ``["zhipu"]``、几个一次性验收脚本的 ``["deepseek"]``)。
    原行为: 循环一次不跑, 抛 ``All providers exhausted for chat: `` —— 冒号后面
    **什么都没有**, 与 2026-08-16 那次「空 key 静默三周」是同一个形状。
    ⇒ 现在明确说出是哪一种空: 槽本身空 / 过滤器一个都没匹配上(并列出槽里实际有哪些账号)。
    """
    if chain and all(_account_disabled(a, slot.value) for a in chain):
        return "provider_disabled"
    if chain is not None:
        have = sorted({a for a, _m in SLOT_MODELS.get(slot, [])})
        reason = (f"no_candidates: account filter {list(chain)} matches nothing in the "
                  f"{slot.value} chain (accounts on it: {have})")
    else:
        reason = f"no_candidates: the {slot.value} chain is empty"
    logger.error(f"[{tag}] slot={slot.value} {reason} — no channel to try, failing explicitly")
    return reason


_finish_reason_observer: ContextVar[Optional[Callable[[Optional[str]], None]]] = ContextVar(
    "llm_finish_reason_observer", default=None,
)


# Which account/model actually answered (training-corpus provenance, 2026-11-29).
# A capture site calls ``begin_served_capture()`` right before its LLM call and reads
# ``holder.get("served_by")`` after it; the router fills it on the accepted attempt.
# Only a holder is set (never reset), so it is safe inside async generators.
_served_holder: ContextVar[Optional[Dict[str, str]]] = ContextVar("llm_served_holder", default=None)


def begin_served_capture() -> Dict[str, str]:
    holder: Dict[str, str] = {}
    _served_holder.set(holder)
    return holder


def _model_id(name: str) -> str:
    return name.strip().casefold().removesuffix(":latest")


def _note_served(account: str, model: str, reported_model=None) -> bool:
    reported = "" if reported_model is None else str(reported_model).strip()
    if reported and _model_id(reported) != _model_id(model):
        logger.warning("[llm_served] model mismatch account=%s configured=%s reported=%r",
                       account, model, reported_model)
        holder = _served_holder.get()
        if holder is not None:
            holder.pop("served_by", None)
            holder.pop("student_final", None)
        return False
    logger.info("[llm_served] %s/%s", account, model)
    holder = _served_holder.get()
    if holder is not None:
        holder["served_by"] = f"{account}/{model}"
    return True


async def text_with_finish_reason(generate: Awaitable[str]) -> Tuple[str, Optional[str]]:
    """Observe the final provider response through a text-only LLM adapter."""
    finish_reason = None

    def observe(reason: Optional[str]) -> None:
        nonlocal finish_reason
        finish_reason = reason

    token = _finish_reason_observer.set(observe)
    try:
        text = await generate
        return text, finish_reason
    finally:
        _finish_reason_observer.reset(token)


_MEDIA_TYPES = frozenset({
    "image_url", "video_url", "audio_url", "input_audio",
    "input_image", "input_video", "file", "input_file",
})


def is_vision_request(slot: SLOT, messages: List[Any]) -> bool:
    return slot in (SLOT.VL, SLOT.WAREHOUSE_VL) or any(
        isinstance(part, dict) and isinstance(part.get("type"), str) and part["type"] in _MEDIA_TYPES
        for message in messages
        if isinstance(message, dict) and isinstance(message.get("content"), list)
        for part in message["content"]
    )


def _check_request_policy(slot: SLOT, payload: Dict[str, Any], chain: Optional[List[str]]) -> None:
    visual = is_vision_request(slot, payload.get("messages") or [])
    if visual:
        require_aliyun()
    if chain and all(_account_disabled(account, slot.value) for account in chain):
        raise LLMChainExhausted(slot.value, [f"{account}: provider_disabled" for account in chain])
    if not visual:
        return
    # Public manual chat and authenticated internal callers can already have
    # all-factory redaction enabled. The /api/llm endpoints check their own tenant.
    if not _egress_factory() and not _egress_all_factories.get():
        raise EgressRedactionError("NoEgressFactoryError")


async def call_chain(
    slot: SLOT,
    payload: Dict[str, Any],
    chain: Optional[List[str]] = None,
    timeout: Optional[float] = None,
    total_timeout: Optional[float] = None,
    content_validator: Optional[Callable[[str], Optional[str]]] = None,
    body_validator: Optional[Callable[[Dict[str, Any]], Optional[str]]] = None,
    *,
    chart_background: Optional[bool] = None,
    free_decision_logprobs_only: bool = False,
    ordered_accounts: bool = False,
) -> Dict[str, Any]:
    """见 ``_call_chain_attempts``。先查好本厂工艺保密产品名 (在每次尝试的超时之外, 库慢不会被当成供应商超时
    去熔断健康的供应商; 换下一家重试也不再查库); 查不了抛 EgressRedactionError, 一个字节都不发。"""
    _check_request_policy(slot, payload, chain)
    names_token = await prefetch_names_for_request()
    try:
        body = await _call_chain_attempts(slot, payload, chain, timeout, total_timeout,
                                         content_validator, body_validator,
                                         chart_background=chart_background,
                                         free_decision_logprobs_only=free_decision_logprobs_only,
                                         ordered_accounts=ordered_accounts)
        observe = _finish_reason_observer.get()
        if observe is not None:
            observe((body.get("choices") or [{}])[0].get("finish_reason"))
        return body
    finally:
        reset_prefetched_names(names_token)


def _request_chain(slot, level_chain):
    from common.stage_decision import requested, enabled
    if slot is SLOT.DECISION and requested():
        return ([("aliyun_c_vl", "glm-5.4")]
                if enabled() and _CHOICE_PAIR.get() == ("aliyun_c_vl", "glm-5.4") else [])
    if slot is SLOT.DECISION and level_chain is None and _CHOICE_PAIR.get() is not None:
        return [_CHOICE_PAIR.get()]
    if _requires_27b(slot):
        # Level pools may still name 8B. Rotate only real requests, never health reads.
        pairs = _build_chain(slot)
        if len(pairs) == 2:
            with _local_lock:
                reverse = _aurora_first.get(slot, False)
                _aurora_first[slot] = not reverse
            if reverse:
                pairs.reverse()
        return pairs
    if level_chain is None:
        return SLOT_MODELS.get(slot, [])
    if not _cloud_enabled(slot.value) and any(a.startswith("aliyun") for a, _ in level_chain):
        return _build_chain(slot)
    return list(level_chain)


async def _call_chain_attempts(
    slot: SLOT,
    payload: Dict[str, Any],
    chain: Optional[List[str]] = None,
    timeout: Optional[float] = None,
    total_timeout: Optional[float] = None,
    content_validator: Optional[Callable[[str], Optional[str]]] = None,
    body_validator: Optional[Callable[[Dict[str, Any]], Optional[str]]] = None,
    *,
    chart_background: Optional[bool] = None,
    free_decision_logprobs_only: bool = False,
    ordered_accounts: bool = False,
) -> Dict[str, Any]:
    """
    Call LLM via provider chain with automatic fallback on 403 FreeTierOnly / 429.

    ``body_validator`` (2026-10-02, SLOT.DECISION) is the same idea as
    ``content_validator`` but sees the whole response body — needed when the
    contract lives outside the assistant text (``choices[0].logprobs``). A
    provider that answers 200 WITHOUT logprobs is silent about it, so the caller
    must be able to reject it and move on. Raising = reject, never propagated.

    ``content_validator`` (2026-07-30) closes the poison-pill hole: return a short
    reason string to REJECT this candidate's output and continue the cascade, or
    None to accept. `_validate_output` can only judge slot-generic shape (empty /
    bad JSON / too short); it cannot know that a syntactically perfect plan carries
    an out-of-contract field. Restaurant T3 hit exactly that — aliyun_c/deepseek-v3.2
    answers correctly with confidence=-1.0, the router counted it as success, and
    every healthy model behind it became unreachable. The caller owns its contract,
    so the caller supplies the predicate. A raising predicate is treated as
    "reject this candidate", never propagated to the user.

    Per-call timeout defaults to 30s. Factory chart planning opts in through
    ``chart_background``: False selects Rex then C/B qwen4-35b-a3b (15s attempt, 18s chain) and True
    selects Aurora (52s attempt, 56s chain). None uses the shared CHART chain.
    Callers with an interactive latency contract may also set ``total_timeout``;
    it is a wall-clock budget for the entire provider cascade, not another
    per-provider allowance.

    The payload's `model` field is OVERWRITTEN per-provider based on SLOT_MODELS.
    Other fields (messages, temperature, max_tokens, etc.) are preserved.

    Returns parsed JSON response from the first successful provider.
    Raises RuntimeError if all providers exhaust.
    """
    from common.ai_level_context import configured_chain
    from common.llm_metrics import begin_level_candidate, finish_level_candidate
    level_chain = configured_chain(slot.value)
    slot_chain = _request_chain(slot, level_chain)
    has_media = any(
        isinstance(message, dict) and isinstance(message.get("content"), list)
        for message in payload.get("messages", [])
    )
    is_factory_chart_plan = slot is SLOT.CHART and chart_background is not None
    explicit_timeout = timeout is not None
    if is_factory_chart_plan:
        if chart_background:
            if level_chain is None:
                slot_chain = [_AURORA_CHART_PAIR]
            attempt_limit = CHART_PLAN_BACKGROUND_ATTEMPT_TIMEOUT_SECONDS
            chain_limit = CHART_PLAN_BACKGROUND_CHAIN_TIMEOUT_SECONDS
        else:
            if level_chain is None and aliyun_enabled():
                # 12-11 (CHART-SLOT-FREE-1211): Rex 8B 仍在链头; 忙 / 超时 / 不合格时接严格 JSON 档实测过的
                # C、B 35B(用真实规划提示词探过)。共享 CHART 链的其它云端候选仍不进前台规划。
                slot_chain = [_LOCAL_PAIR] + _QWEN4_35B_STRICT_JSON_PAIRS
            attempt_limit = CHART_PLAN_ATTEMPT_TIMEOUT_SECONDS
            chain_limit = CHART_PLAN_CHAIN_TIMEOUT_SECONDS
        timeout = attempt_limit if timeout is None else min(timeout, attempt_limit)
        total_timeout = chain_limit if total_timeout is None or total_timeout <= 0 else min(total_timeout, chain_limit)
    elif timeout is None:
        timeout = (_local_27b_attempt_budget(slot, 0)
                   if slot is SLOT.INSIGHTS and _requires_27b(slot) else 30.0)
    if chain is not None:
        # Optional account-filter override (legacy callers pass account names).
        slot_chain = [(ac, m) for (ac, m) in slot_chain if ac in chain]
        if ordered_accounts:
            slot_chain.sort(key=lambda pair: chain.index(pair[0]))
    if free_decision_logprobs_only and _cloud_enabled(slot.value):
        if _ACTION_LOGPROB_CONTEXT.get():
            pool = _action_logprob_chain()
            slot_chain = pool if level_chain is None and chain is None else [p for p in pool if p in slot_chain]
            # Action is restricted to Steve's three approved backup pairs.
            # The registry and expiry gates still run for every call.
        else:
            slot_chain = [p for p in slot_chain if p not in _QWEN4_35B_PAIRS]
        # The combo fallback can only read probabilities from verified free-quota pairs.
        # Apply this after the level override so a DB pool cannot widen the scope.
        slot_chain = [
            pair for pair in slot_chain
            if pair[0] in _FREE_QUOTA_ACCOUNTS and (pair[0] not in _B_ACCOUNT_NAMES or (_ACTION_LOGPROB_CONTEXT.get() and pair in _QWEN4_35B_PAIRS)) and pair in _LOGPROB_VERIFIED
            and (_SAFE_MODELS.get(pair) is not None or (_ACTION_LOGPROB_CONTEXT.get() and pair in _QWEN4_35B_PAIRS))
        ]
    # Only validated JSON generation gets the new tail. Preserve standalone local mode.
    if slot is SLOT.DECISION and _LOCAL_PAIR in slot_chain:
        slot_chain = [p for p in slot_chain if p != _LOCAL_PAIR]
        allow_local = not _cloud_enabled(slot.value) or (content_validator is not None and not REQUEST_PURPOSE_CALL.get())
        if (allow_local and not free_decision_logprobs_only
                and not payload.get("logprobs") and not payload.get("top_logprobs")):
            slot_chain.append(_LOCAL_PAIR)
    if slot is SLOT.DECISION and payload.get("logprobs") and not _ACTION_LOGPROB_CONTEXT.get():
        # 35B 只是短 JSON 的免费尾巴(DECISION-JSON-FREE-1211); 读首 token 概率的调用(choose_qwen)不收。
        slot_chain = [p for p in slot_chain if p not in _QWEN4_35B_PAIRS]
    if not slot_chain:
        # 没有任何通道可试 —— 明确失败, ⛔ 不返回空结构、不静默降级(见 _no_candidates_reason)。
        raise _exhausted(slot, [_no_candidates_reason(slot, chain, "llm_router")], empty_chain=True)
    # SLOT_MODELS order is resolved at request time by _build_chain (expiry-first
    # stable sort over _SLOT_POOLS + _TEXT_TAIL, see _build_chain's docstring) — this
    # function does NOT re-sort it. _refuse_reason drops expired/unsafe entries so
    # heads auto-switch as grants lapse, without anyone hand-reordering the list.
    errors: List[str] = []
    queue_left = _LOCAL_QUEUE_SECONDS
    chain_started = time.monotonic()
    deadline = (
        chain_started + total_timeout
        if total_timeout is not None and total_timeout > 0
        else None
    )

    wait_started = None
    waited_s = 0.0
    wait_budget = max(0.0, float(os.getenv("LLM_LOCAL_BUSY_WAIT_S", "6")))
    retry_chain = slot_chain
    persistent_errors: List[str] = []
    while True:
        errors = list(persistent_errors)
        busy_candidates = []
        local_called = False
        for candidate_index, (account, model) in enumerate(retry_chain):
            now = time.monotonic()
            remaining = deadline - now if deadline is not None else None
            if remaining is not None and remaining <= 0:
                errors.append("chain: total_timeout")
                break
            if not model:
                continue
            attempt_27b = None
            if account == _AURORA_ACCOUNT or (account, model) == _LOCAL_27B_PAIR:
                attempt_27b = _local_27b_attempt_budget(
                    slot, now - chain_started, explicit_timeout=explicit_timeout,
                )
                if attempt_27b <= 0:
                    logger.info("[llm_router] slot=%s %s/%s skipped_27b_late", slot.value, account, model)
                    errors.append(f"{account}/{model}: skipped_27b_late")
                    continue
            # ⛔ Unified billing-safety gate (allowlist ∧ ¬denylist ∧ ¬expired ∧ ¬stale).
            # SAME helper in call_chain_stream so the two paths cannot drift. The router
            # cannot detect a paid 200, so refusing non-ON / expired models here IS the
            # billing guard.
            _refuse = (_configured_candidate_refusal(slot, account, model) if level_chain is not None else None)
            _refuse = _refuse or _slot_refuse_reason(slot, account, model)
            if _refuse:
                logger.error(
                    f"[llm_router] slot={slot.value} refusing {account}/{model} "
                    f"({_refuse}) — protecting billing"
                )
                errors.append(f"{account}/{model}: {_refuse}")
                continue
            quota_key = f"{account}/{model}"
            cb_key = quota_key
            if attempt_27b is not None and slot is SLOT.INSIGHTS and _requires_27b(slot):
                cb_key = f"{quota_key}/insights-nonstream"

            # Circuit breaker — skip this (account,model) if in cooldown after CB_THRESHOLD fails
            if _cb_should_skip(cb_key):
                logger.info(
                    f"[llm_router] slot={slot.value} skipping {account}/{model} "
                    f"(circuit breaker open, cooldown {_cb_limits(cb_key)[1]}s)"
                )
                errors.append(f"{cb_key}: cb_open")
                continue

            # Quota-exhaustion skip — a model known free-quota-exhausted is skipped
            # for QUOTA_SKIP_TTL instead of re-probed (and re-403'd) every request.
            if _quota_should_skip(quota_key):
                logger.info(
                    f"[llm_router] slot={slot.value} skipping {account}/{model} "
                    f"(quota-exhausted, re-probe after TTL)"
                )
                errors.append(f"{account}/{model}: quota_skip")
                continue

            base_url, api_key = _provider_config(account)
            if not api_key:
                _note_empty_key("llm_router", account, errors)
                continue

            req_payload = _apply_slot_params(
                slot, account, model,
                _normalize_payload_for_provider({**payload, "model": model}, account),
            )
            headers = _auth_headers(account, api_key)
            holds_local = False
            if account in (_LOCAL_ACCOUNT, _AURORA_ACCOUNT):
                queued = attempt_27b is not None and _requires_27b(slot)
                wait = min(queue_left, remaining if remaining is not None else queue_left) if queued else 0
                if queued:
                    wait = min(wait, _local_chain_limit(slot, explicit_timeout=explicit_timeout) - (now - chain_started))
                before = asyncio.get_running_loop().time()
                acquired = await _local_acquire((account, model), wait=wait, cb_key=cb_key)
                queue_left -= asyncio.get_running_loop().time() - before
                if not acquired:
                    logger.info(f"[llm_router] slot={slot.value} {account}/{model} busy — trying next candidate")
                    errors.append(f"{account}/{model}: local_busy")
                    busy_candidates.append((account, model))
                    continue
                if queued:
                    now = time.monotonic()
                    remaining = deadline - now if deadline is not None else None
                    attempt_27b = _local_27b_attempt_budget(
                        slot, now - chain_started, explicit_timeout=explicit_timeout,
                    )
                    if attempt_27b <= 0 or (remaining is not None and remaining <= 0):
                        _local_release((account, model))
                        errors.append(f"{account}/{model}: local_busy")
                        continue
                holds_local = True
                local_called = True

            candidate_usage = begin_level_candidate()
            accepted = False
            attempt_started = time.monotonic()
            try:
                logger.debug(f"[llm_router] slot={slot.value} try {account}/{model}")
                request_timeout = _budgeted_attempt_timeout(
                    slot,
                    timeout,
                    remaining,
                    has_callable_fallback=_has_callable_fallback(
                        slot,
                        retry_chain,
                        candidate_index + 1,
                    ),
                )
                if holds_local and not is_factory_chart_plan and not _requires_27b(slot):
                    request_timeout = min(request_timeout, _LOCAL_ATTEMPT_TIMEOUT_S)
                if attempt_27b is not None:
                    request_timeout = min(request_timeout, attempt_27b)
                if account == _LOCAL_ACCOUNT:
                    # 告诉 mini 上的代理我们最多等多久: 到点没轮到就不再发给模型, 到点没答完就停掉这次生成。
                    # 否则这边超时了, 那边照样排队跑完, 下一个请求排在没人读的工作后面 (CHAT-BUSY-1213)。
                    # 比自己的超时早一点 (最多 0.5s), 让代理的「没轮到」回得来, 而不是和这边的超时撞在一起。
                    headers = {**headers, _LOCAL_DEADLINE_HEADER: str(_local_deadline_ms(request_timeout))}
                is_aurora_chart = account == _AURORA_CHART_PAIR[0]
                # Apr 28 2026 (post-review P1, then reviewer round 2 correction):
                # API consistency only — bare `timeout=timeout` and
                # `timeout=httpx.Timeout(timeout)` are EQUIVALENT in httpx (a bare
                # float is shorthand that sets connect=read=write=pool=value, all
                # independent budgets). Phase timeouts are NOT summed. The earlier
                # commit message claim about "TOTAL timeout / 7.5s per phase" was
                # wrong. Keeping the explicit form matches `call_chain_stream`
                # below for readability — no behavior change.
                if is_aurora_chart or account == _AURORA_ACCOUNT:
                    post = _post_while_f006_idle(
                        _client_for(account), f"{base_url}/chat/completions",
                        headers=headers, payload=req_payload, timeout=request_timeout,
                    )
                elif account == "anthropic":
                    post = _post_anthropic(_client_for(account), slot, model, base_url, headers, req_payload,
                                           request_timeout)
                else:
                    post = _client_for(account).post(
                        f"{base_url}/chat/completions",
                        headers=headers,
                        json=req_payload,
                        timeout=httpx.Timeout(request_timeout),
                    )
                with routed_send(account, f"{base_url}/chat/completions", decision=slot is SLOT.DECISION,
                                 glm_choice=model == "glm-5.4"):
                    resp = await asyncio.wait_for(post, timeout=request_timeout)
                body_text = resp.text  # may trigger aread() internally

                if 200 <= resp.status_code < 300:
                    body_json = resp.json()
                    upstream_error = _extract_upstream_error(body_json)
                    if upstream_error:
                        if has_media:
                            upstream_error = "upstream_media_error"
                        _cb_record_failure(cb_key)
                        if _is_quota_exhausted(resp.status_code, body_text):
                            _quota_record_exhausted(quota_key)
                            errors.append(
                                f"{account}/{model}: quota_error_body_{upstream_error}"
                            )
                        else:
                            errors.append(
                                f"{account}/{model}: error_body_{upstream_error}"
                            )
                        logger.warning(
                            f"[llm_router] slot={slot.value} {account}/{model} "
                            f"returned a 2xx error body ({upstream_error}) — falling back"
                        )
                        continue
                    # Layer 4 — outcome validation: a 2xx with empty / garbage / invalid-
                    # JSON body is NOT success. Fall to the next chain entry instead of
                    # handing garbage to the caller (do NOT record CB success on bad output).
                    content = _extract_content(body_json)
                    if not content and _has_valid_tool_calls(
                        bool(req_payload.get("tools")), body_json
                    ):
                        # function-calling answer: empty text is the NORMAL shape here,
                        # the answer lives in `tool_calls` (returned as-is below).
                        invalid = None
                    else:
                        invalid = _validate_output(slot, content)
                    if not invalid and content_validator is not None:
                        try:
                            invalid = content_validator(content)
                        except Exception as exc:  # noqa: BLE001
                            # A buggy caller predicate must not turn a working provider
                            # cascade into a 500 — degrade to "this candidate is no good".
                            invalid = f"validator_error_{type(exc).__name__}"
                    if not invalid and body_validator is not None:
                        try:
                            invalid = body_validator(body_json)
                        except Exception as exc:  # noqa: BLE001
                            invalid = f"body_validator_error_{type(exc).__name__}"
                    if invalid:
                        logger.warning(
                            f"[llm_router] slot={slot.value} {account}/{model} output "
                            f"invalid ({invalid}) — falling back"
                        )
                        errors.append(f"{account}/{model}: invalid_{invalid}")
                        continue
                    _cb_record_success(cb_key)
                    _local_busy_clear(cb_key)
                    _quota_record_success(quota_key)
                    if _ACTION_LOGPROB_CONTEXT.get() and (account, model) in _QWEN4_35B_PAIRS:
                        usage = body_json.get("usage")
                        if (isinstance(usage, dict) and all(
                            type(usage.get(k)) is int and usage[k] >= 0
                            for k in ("prompt_tokens", "completion_tokens")
                        )):
                            logger.info("ACTION_POOL_USAGE account=%s model=%s prompt_tokens=%d completion_tokens=%d",
                                        account, model, usage["prompt_tokens"], usage["completion_tokens"])
                        else:
                            logger.info("ACTION_POOL_USAGE account=%s model=%s usage=missing", account, model)
                    _log_cache_and_record_budget(slot.value, account, model, body_json)
                    finished = time.monotonic()
                    logger.info(f"[llm_router] slot={slot.value} OK via {account}/{model} elapsed_ms={int((finished - attempt_started) * 1000)} chain_ms={int((finished - chain_started) * 1000)}" + (f" waited_ms={int(waited_s * 1000)}" if wait_started is not None else ""))
                    # Cloud providers can return a dated snapshot for the configured alias.
                    reported = body_json.get("model") if _requires_27b(slot) else None
                    verified = _note_served(account, model, reported)
                    holder = _served_holder.get()
                    if verified and holder is not None and holder.get("student_watch") == "1":
                        choices = body_json.get("choices")
                        if (slot == SLOT.INSIGHTS and not errors and wait_started is None
                                and isinstance(choices, list) and len(choices) == 1
                                and isinstance(choices[0], dict) and isinstance(choices[0].get("message"), dict)
                                and not choices[0]["message"].get("tool_calls")
                                and not choices[0]["message"].get("function_call")):
                            holder["student_final"] = "1"
                    if verified and _requires_27b(slot):
                        logger.info("[local-result] slot=%s served_by=%s/%s", slot.value, account, model)
                    accepted = True
                    return body_json

                if account == _AURORA_CHART_PAIR[0] and resp.status_code == 429:
                    errors.append(f"{account}/{model}: local_busy")
                    continue
                if account == _LOCAL_ACCOUNT and _proxy_says_busy(resp.status_code, body_text, resp.headers):
                    # 排队没轮到, 请求没进模型: 忙不是故障, 不记熔断 (与进程内并发闸同一口径)。
                    # 否则探针那样的并发会两次排队超时就把 8B 熔断 60 秒, 之后的决策全部退成点按钮。
                    # 连着轮不到则算槽被占死, 照常记 (见 _local_busy_is_stuck)。
                    stuck = _local_busy_is_stuck(cb_key)
                    if stuck:
                        _cb_record_failure(cb_key)
                    logger.info(f"[llm_router] slot={slot.value} {account}/{model} busy at proxy — "
                                f"{'slot looks stuck, counted' if stuck else 'not a failure'}")
                    errors.append(f"{account}/{model}: local_busy")
                    continue
                if _is_quota_exhausted(resp.status_code, body_text):
                    _cb_record_failure(cb_key)
                    _quota_record_exhausted(quota_key)
                    fails = _CB_FAILURES.get(cb_key, 0)
                    logger.warning(
                        f"[llm_router] slot={slot.value} {account}/{model} "
                        f"quota exhausted (status={resp.status_code}, "
                        f"cb_fails={fails}/{_cb_limits(cb_key)[0]}), skip {QUOTA_SKIP_TTL/3600:.0f}h, falling back"
                    )
                    errors.append(f"{account}/{model}: quota {resp.status_code}")
                    continue

                # Other errors: don't blindly fallback — log and raise
                _cb_record_failure(cb_key)
                fails = _CB_FAILURES.get(cb_key, 0)
                diagnostic = "media response" if has_media else body_text[:200]
                logger.error(
                    f"[llm_router] slot={slot.value} {account}/{model} "
                    f"error status={resp.status_code} (cb_fails={fails}/{_cb_limits(cb_key)[0]}): "
                    f"{diagnostic}"
                )
                errors.append(f"{account}/{model}: http {resp.status_code}")
                # Non-quota errors still fall through to next provider since the
                # endpoint may transiently be broken. Net: we try all providers.
                continue

            except _F006ChartPriority:
                errors.append(f"{account}/{model}: f006_priority")
                continue
            except _UntranslatableRequest as e:
                # 请求形状这一家表达不了(音频/文件/强制工具) —— 供应商本身是好的, 不记熔断, 换下一家
                logger.warning(f"[llm_router] {account}/{model} cannot serve this request shape: {e}")
                errors.append(f"{account}/{model}: untranslatable")
                continue
            except asyncio.TimeoutError:
                _cb_record_failure(cb_key)
                fails = _CB_FAILURES.get(cb_key, 0)
                logger.warning(
                    f"[llm_router] {account}/{model} timeout "
                    f"(cb_fails={fails}/{_cb_limits(cb_key)[0]})"
                )
                errors.append(f"{account}/{model}: timeout")
                continue
            except EgressRedactionError:
                # 本地脱敏失败: 没有任何内容出境; 换候选只会再失败, 也不是供应商故障 → 不记熔断, 直接抛
                raise
            except Exception as e:
                _cb_record_failure(cb_key)
                fails = _CB_FAILURES.get(cb_key, 0)
                diagnostic = type(e).__name__ if has_media else str(e)
                logger.warning(
                    f"[llm_router] {account}/{model} exception "
                    f"(cb_fails={fails}/{_cb_limits(cb_key)[0]}): {diagnostic}"
                )
                reason = "timeout" if is_factory_chart_plan and isinstance(e, httpx.TimeoutException) else type(e).__name__
                errors.append(f"{account}/{model}: {reason}")
                continue
            finally:
                finish_level_candidate(candidate_usage, accepted=accepted)
                if holds_local:
                    _local_release((account, model))

        can_wait = bool(busy_candidates) and not local_called and not _requires_27b(slot)
        if not can_wait or wait_budget <= 0:
            break
        now = time.monotonic()
        if wait_started is None:
            wait_started = now
        remaining_wait = wait_budget - (now - wait_started)
        if deadline is not None:
            remaining_wait = min(remaining_wait, deadline - now)
        if remaining_wait <= 0:
            break
        persistent_errors = [error for error in errors if not (
            error.startswith(_LOCAL_ACCOUNT + "/") and error.endswith(": local_busy")
        )]
        retry_chain = busy_candidates
        before_sleep = time.monotonic()
        await asyncio.sleep(min(0.3, remaining_wait))
        waited_s += time.monotonic() - before_sleep
        if time.monotonic() - wait_started >= wait_budget or (deadline is not None and time.monotonic() >= deadline):
            break
    if can_wait:
        logger.info("[llm_router] slot=%s exhausted waited_ms=%d reason=local_busy", slot.value, int(waited_s * 1000))
    raise _exhausted(slot, errors)


# ---------------------------------------------------------------------------
# OpenAI Decisions API (2026-11-12, LLM-PROVIDER-SWITCH): 意图细选的原生全选项概率
# ---------------------------------------------------------------------------
#: 细选用的决策模型。不进任何 chat 链(它在这里只回答「选哪一项、各项概率」)。
DECISION_CHOICE_PAIR: Tuple[str, str] = ("openai", "gpt-6-luna")
_decisions_guard = DecisionsGuard()


def _choice_distribution(body: Dict[str, Any], name: str, values: List[str]) -> Optional[Dict[str, float]]:
    """Decisions 响应 -> {选项值: 概率}; 形状不对 / 概率非法 / 选项集合对不上 -> None (⛔ 不补、不归一化)。"""
    import math
    rows = body.get("answers")
    if not isinstance(rows, list):
        return None
    answers = [a for a in rows
               if isinstance(a, dict) and a.get("name") == name and a.get("type") == "choice"]
    if len(answers) != 1:
        return None
    rows = answers[0].get("probabilities")
    if not isinstance(rows, list):
        return None
    out: Dict[str, float] = {}
    for row in rows:
        if not isinstance(row, dict):
            return None
        value, prob = row.get("value"), row.get("probability")
        if (not isinstance(value, str) or value in out or isinstance(prob, bool)
                or not isinstance(prob, (int, float)) or not math.isfinite(prob) or not 0 <= prob <= 1):
            return None
        out[value] = float(prob)
    return out if set(out) == set(values) else None


def _decision_refused(body: Dict[str, Any], question: Union[Dict[str, Any], List[Dict[str, Any]]]) -> bool:
    """模型对这道题明确拒答 (HTTP 200, ``type="refusal"``)。只认名字与数量都对得上的答复; 其余坏形状仍算响应损坏。

    拒答随这句话的候选内容而变, 说明端点是通的 ⇒ 这一轮照样没有分布 (走备用路), 但不进端点熔断:
    否则两句被拒答的话会让后面几秒里所有句子都问不到决策模型 (2026-11-25 上线实测)。"""
    questions = question if isinstance(question, list) else [question]
    rows = body.get("answers")
    if not isinstance(rows, list) or not all(isinstance(a, dict) for a in rows):
        return False
    return ([a.get("name") for a in rows] == [q["name"] for q in questions]
            and any(a.get("type") == "refusal" for a in rows))


async def _post_decisions(
    messages: List[Dict[str, Any]],
    question: Union[Dict[str, Any], List[Dict[str, Any]]],
    parse: Callable[[Dict[str, Any]], Any],
    *,
    slot_label: str,
    timeout: float,
    pair: Optional[Tuple[str, str]] = None,
) -> Any:
    """Post one redacted, budgeted Decisions request through its lane's pool."""
    from common.ai_level_context import configured_chain
    if configured_chain("decision") is not None:
        raise LLMChainExhausted(slot_label, ["native: configured_chain"])
    account, model = pair or DECISION_CHOICE_PAIR
    cb_key = f"{account}/{model}"
    proxy_url = egress_proxy_url()
    enabled = decision_choice_enabled() if pair is None else _paid_provider_enabled(account)
    if not enabled or not proxy_url:
        record_decision_outcome(slot_label, "not_configured")
        raise LLMChainExhausted(slot_label, [f"{cb_key}: not_enabled"])
    refuse = _refuse_reason(account, model)
    if refuse:
        record_decision_outcome(slot_label, "refused")
        raise LLMChainExhausted(slot_label, [f"{cb_key}: {refuse}"])
    if _quota_should_skip(cb_key):
        record_decision_outcome(slot_label, "quota_skip")
        raise LLMChainExhausted(slot_label, [f"{cb_key}: quota_skip"])
    base_url, api_key = _provider_config(account)
    if not api_key:
        errors: List[str] = []
        _note_empty_key("llm_router_decision", account, errors)
        record_decision_outcome(slot_label, "not_configured")
        raise LLMChainExhausted(slot_label, errors)
    url = f"{base_url.rstrip('/')}/decisions"
    admission, skip_reason = _decisions_guard.admit((url, proxy_url), slot_label)
    if admission is None:
        record_decision_outcome(slot_label, skip_reason)
        raise LLMChainExhausted(slot_label, [f"{cb_key}: {skip_reason}"])

    network_started = False

    async def send() -> httpx.Response:
        nonlocal network_started
        names_token = await prefetch_names_for_request()
        try:
            client = get_decision_http_client(slot_label, proxy_url)
            clean = [m for m in messages if not (isinstance(m, dict) and m.get("partial"))]
            redacted, _tokens = await client.redact_chat_payload({"model": model, "messages": clean})
            system = "\n".join(str(m.get("content") or "") for m in redacted["messages"] if m.get("role") == "system")
            user = "\n".join(str(m.get("content") or "") for m in redacted["messages"] if m.get("role") == "user")
            questions = question if isinstance(question, list) else [question]
            body = {"model": model, "input": user, "questions": [dict(q, instructions=system) for q in questions]}
            network_started = True
            return await client.post(url, headers=_auth_headers(account, api_key), json=body,
                                     timeout=httpx.Timeout(timeout, pool=min(timeout, DECISIONS_POOL_WAIT_SECONDS)))
        finally:
            reset_prefetched_names(names_token)

    outcome = "cancelled"
    healthy = None
    from common.llm_metrics import begin_level_candidate, finish_level_candidate
    candidate_usage = begin_level_candidate()
    try:
        resp = await asyncio.wait_for(send(), timeout=timeout)
        if not (200 <= resp.status_code < 300):
            healthy = False
            if _is_quota_exhausted(resp.status_code, resp.text):
                outcome = "quota_exhausted"
                _quota_record_exhausted(cb_key)
                raise LLMChainExhausted(slot_label, [f"{cb_key}: quota {resp.status_code}"])
            outcome = "rate_limited" if resp.status_code == 429 else "http_error"
            logger.warning("[llm_router] decision %s http %d", cb_key, resp.status_code)
            raise LLMChainExhausted(slot_label, [f"{cb_key}: http {resp.status_code}"])
        try:
            parsed = resp.json()
        except ValueError:
            parsed = {}
        value = parse(parsed) if isinstance(parsed, dict) else None
        if value is None and isinstance(parsed, dict) and _decision_refused(parsed, question):
            outcome = "model_refusal"
            logger.warning("[llm_router] decision %s refused by model", cb_key)
            raise LLMChainExhausted(slot_label, [f"{cb_key}: model_refusal"])
        if value is None:
            outcome, healthy = "invalid_response", False
            kind = ("choice_distribution" if isinstance(question, list) or question["type"] == "choice"
                    else "predicate_probability")
            raise LLMChainExhausted(slot_label, [f"{cb_key}: invalid_{kind}"])
        outcome, healthy = "success", True
        _quota_record_success(cb_key)
        usage = parsed.get("usage") or {}
        if not isinstance(usage, dict):
            usage = {}
        _log_cache_and_record_budget(slot_label, account, model, {"usage": {
            "prompt_tokens": usage.get("input_tokens") or 0,
            "completion_tokens": usage.get("output_tokens") or 0,
            "prompt_tokens_details": usage.get("input_tokens_details") or {}}})
        logger.info(f"[llm_router] decision OK via {cb_key}")
        return value
    except EgressRedactionError:
        outcome = "redaction_refused"
        raise
    except httpx.PoolTimeout:
        outcome = "pool_timeout"
        raise LLMChainExhausted(slot_label, [f"{cb_key}: pool_timeout"]) from None
    except (asyncio.TimeoutError, httpx.TimeoutException):
        outcome = "timeout"
        if network_started:
            healthy = False
        raise LLMChainExhausted(slot_label, [f"{cb_key}: timeout"]) from None
    except LLMChainExhausted:
        raise
    except Exception as exc:  # noqa: BLE001
        outcome = "network_error" if network_started else "local_error"
        if network_started and healthy is None:
            healthy = False
        raise LLMChainExhausted(slot_label, [f"{cb_key}: {type(exc).__name__}"]) from None
    finally:
        finish_level_candidate(candidate_usage, accepted=outcome == "success")
        _decisions_guard.finish(admission, healthy=healthy, timeout=outcome == "timeout")
        record_decision_outcome(slot_label, outcome)


async def call_decision_choice(
    messages: List[Dict[str, Any]],
    choices: List[Tuple[str, str]],
    *,
    name: str = "intent",
    timeout: float = 6.0,
    pair: Optional[Tuple[str, str]] = None,
) -> Dict[str, float]:
    """单选题交给 OpenAI Decisions API(gpt-6-luna), 返回每个选项的原生概率。

    ``choices`` = [(选项值, 说明)]。失败一律抛 :class:`LLMChainExhausted`(调用方回落读概率链), ⛔ 不编概率、不默认第一项。
    """
    values = [v for v, _d in choices]
    if not values or len(set(values)) != len(values):
        raise ValueError("decision choices must be non-empty and unique")
    question = {"type": "choice", "name": name,
                "choices": [{"value": v, "description": d} for v, d in choices]}
    return await _post_decisions(messages, question, lambda body: _choice_distribution(body, name, values),
                                 slot_label="decision_choice", timeout=timeout, pair=pair)


async def call_decision_choice_batch(
    messages: List[Dict[str, Any]],
    choices: Dict[str, List[Tuple[str, str]]],
    *,
    timeout: float = 6.0,
    pair: Optional[Tuple[str, str]] = None,
) -> Dict[str, Dict[str, float]]:
    """Return complete native distributions from one Decisions request."""
    if not choices:
        raise ValueError("decision batch must contain choices")
    questions = []
    for name, options in choices.items():
        ids = [value for value, _ in options]
        if not ids or len(set(ids)) != len(ids):
            raise ValueError("decision choices must be non-empty and unique")
        questions.append({"type": "choice", "name": name,
                          "choices": [{"value": value, "description": label} for value, label in options]})

    def parse(body):
        results = {name: _choice_distribution(body, name, [v for v, _ in opts]) for name, opts in choices.items()}
        if not isinstance(body.get("answers"), list) or len(body["answers"]) != len(choices) or None in results.values():
            return None
        return results

    return await _post_decisions(messages, questions, parse, slot_label="decision_choice", timeout=timeout, pair=pair)


def _predicate_probability(body: Dict[str, Any], name: str) -> Optional[float]:
    """Decisions 响应 -> 判断题为真的概率; 形状不对 / 概率非法 -> None (⛔ 不补)。"""
    import math
    rows = body.get("answers")
    if not isinstance(rows, list):
        return None
    answers = [a for a in rows
               if isinstance(a, dict) and a.get("name") == name and a.get("type") == "predicate"]
    if len(answers) != 1:
        return None
    prob = answers[0].get("probability")
    if isinstance(prob, bool) or not isinstance(prob, (int, float)) or not math.isfinite(prob) or not 0 <= prob <= 1:
        return None
    return float(prob)


async def call_decision_predicate(
    instructions: str,
    text: str,
    *,
    name: str = "needs_clarification",
    timeout: float = 6.0,
    pair: Optional[Tuple[str, str]] = None,
) -> float:
    """判断题交给 OpenAI Decisions API(gpt-6-luna), 返回「为真」的原生概率 (第三批: 这一轮是否必须先问)。

    与 :func:`call_decision_choice` 同一个出口、同一套脱敏与计费护栏; 失败一律抛 :class:`LLMChainExhausted`。
    """
    messages = [{"role": "system", "content": instructions}, {"role": "user", "content": text}]
    return await _post_decisions(messages, {"type": "predicate", "name": name},
                                 lambda body: _predicate_probability(body, name),
                                 slot_label="decision_predicate", timeout=timeout, pair=pair)


# ---------------------------------------------------------------------------
# 阿里云专用决策模型 decision-model (SystemOne 接口) —— Luna 之后的组合退路里「选意图」那一半
# (INTENT-DISTILL 批次 2, 2026-11-12; 读数见 Documents/Cretas意图蒸馏-20261111/decision-model-compare-20261112.md)
# ---------------------------------------------------------------------------
#: 2026-11-25 Steve 定(B467): 只用 A、C ⇒ 原 B 账号这一对停用(账号在 `_DISABLED_ACCOUNTS`)。
#: 2026-11-26 (B481) Steve 确认 C 账号也有 decision-model-preview 且纯免费 ⇒ 改用 C 账号这一对, 「选意图」那一跳恢复。
ALIYUN_DECISION_PAIR: Tuple[str, str] = ("aliyun_c_vl", "decision-model")
#: 端点只认工作区专属地址(…/compatible-mode/v1/systemone), 没有通用默认 ⇒ 空 = 这一跳不发请求、计数跳过。
ALIYUN_DECISION_URL_ENV = "LLM_ALIYUN_C_DECISION_URL"
#: 2026-11-30 (AI-DECISION-HOTFIX-1130) Steve: B 恢复。B 工作空间(LLM_ALIYUN_DECISION_URL, ws-0ru7…)只认 B key,
#: A/C key 打过去是 access_denied ⇒ 每一对用**自己账号**的 key(`_provider_config(account)`)配自己的端点变量。
#: 回落顺序 ① B 工作空间决策模型 → ② C 工作空间 decision-model; 都在 `DECISION_ALIYUN_ALLOWLIST` 里。
#: 2026-12-14: 阿里云把模型名 decision-model-preview 改为 decision-model (旧名 14:27 起 404 model_not_found;
#: 47 上实测新名 B 200, 返回仍带 probabilities)。
ALIYUN_B_DECISION_PAIR: Tuple[str, str] = ("aliyun_b_vl", "decision-model")
ALIYUN_B_DECISION_URL_ENV = "LLM_ALIYUN_DECISION_URL"
ALIYUN_DECISION_PAIRS: Tuple[Tuple[str, str], ...] = (ALIYUN_B_DECISION_PAIR, ALIYUN_DECISION_PAIR)
_ALIYUN_DECISION_URL_ENVS: Dict[Tuple[str, str], str] = {
    ALIYUN_B_DECISION_PAIR: ALIYUN_B_DECISION_URL_ENV,
    ALIYUN_DECISION_PAIR: ALIYUN_DECISION_URL_ENV,
}
#: 2026-12-05 B 工作区 2/4/8 并发各 20 次无 429, p95 189/185/195 ms; 每 worker 默认 8。
ALIYUN_DECISION_MAX_INFLIGHT_ENV = "LLM_ALIYUN_DECISION_MAX_INFLIGHT"
ALIYUN_C_DECISION_MAX_INFLIGHT_ENV = "LLM_ALIYUN_C_DECISION_MAX_INFLIGHT"
_B_DECISION_QUOTA_LAST_ALERT = None
_ALIYUN_DECISION_SEMAPHORES: Dict[int, asyncio.Semaphore] = {}
_ALIYUN_C_DECISION_SEMAPHORES: Dict[int, asyncio.Semaphore] = {}


def _aliyun_decision_pair_enabled(pair: Tuple[str, str]) -> bool:
    if _account_disabled(pair[0], "decision") or not _in_decision_allowlist(pair):
        return False
    if not (os.getenv(_ALIYUN_DECISION_URL_ENVS[pair]) or "").strip():
        return False
    return bool(_provider_config(pair[0])[1])


def stage_allowed_pairs() -> List[Tuple[str, str]]:
    """Free (account, model) pairs this router routes to: every slot chain plus the Aliyun decision pairs.
    Paid accounts and paid-denied models are excluded. Read-only; local stage uses it for its model guard."""
    pairs: List[Tuple[str, str]] = []
    for slot in SLOT:
        pairs += _build_chain(slot)
    pairs += [p for p in ALIYUN_DECISION_PAIRS if not _account_disabled(p[0], "decision")]
    return _dedup_chain([p for p in pairs if p[0] not in _PAID_ACCOUNTS and not is_paid_denied(p[1])])


def aliyun_decision_enabled() -> bool:
    """① B 或 ② C 任一对: 账号没停用、在白名单、配了端点且 key 非空。读 env(不缓存)。"""
    return (any(_aliyun_decision_pair_enabled(p) for p in ALIYUN_DECISION_PAIRS)
            or (decision_cloud_enabled() and bool(_glm_accounts())))


def _aliyun_decision_semaphore() -> asyncio.Semaphore:
    """每个事件循环一把(uvicorn 每 worker 一个循环; 测试里 asyncio.run 每次新循环)。"""
    loop = asyncio.get_running_loop()
    sem = _ALIYUN_DECISION_SEMAPHORES.get(id(loop))
    if sem is None:
        try:
            n = max(1, int((os.getenv(ALIYUN_DECISION_MAX_INFLIGHT_ENV) or "8").strip() or 8))
        except ValueError:
            n = 8
        sem = asyncio.Semaphore(n)
        _ALIYUN_DECISION_SEMAPHORES.clear()  # 旧循环的锁不再有用
        _ALIYUN_DECISION_SEMAPHORES[id(loop)] = sem
    return sem


def _systemone_choice(body: Dict[str, Any], name: str, values: List[str]) -> Optional[Dict[str, float]]:
    """SystemOne 响应 -> {选项: 概率}; 形状不对 / 概率非法 / 选项集合对不上 -> None (⛔ 不补、不归一化)。"""
    import math
    ans = ((body or {}).get("answers") or {}).get(name) if isinstance((body or {}).get("answers"), dict) else None
    probs = ans.get("probabilities") if isinstance(ans, dict) else None
    if not isinstance(probs, dict):
        return None
    out: Dict[str, float] = {}
    for k, v in probs.items():
        if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v) or not 0 <= v <= 1:
            return None
        out[str(k)] = float(v)
    return out if set(out) == set(values) else None


class DecisionChoiceDistribution(dict):
    """A normal probability mapping with the workspace that actually answered."""

    def __init__(self, values, account):
        super().__init__(values)
        self.account = account


def _choice_request(state, choices, name, *, compact=False):
    """Ollama proxy strips logprobs. Request the original criteria as a typed distribution."""
    import math

    criteria = dict(choices)
    if not criteria or len(criteria) != len(choices):
        raise ValueError("decision choices must be non-empty and unique")
    values = list(criteria)
    if compact:
        keys = {str(i): key for i, key in enumerate(values, 1)}
        criteria = {i: criteria[key] for i, key in keys.items()}
    question = {name: {"type": "choice", "criteria": criteria}}
    distribution = {"type": "object", "required": list(criteria), "additionalProperties": False,
                    "properties": {k: {"type": "number", "minimum": 0, "maximum": 1} for k in criteria}}
    schema = {"type": "object", "required": ["probabilities"], "additionalProperties": False,
              "properties": {"probabilities": distribution}}
    if compact:
        del distribution["required"]
        distribution["minProperties"] = 1
        output = '仅输出单行紧凑 JSON {"probabilities":{"选项编号":概率}}。列出所有非零概率，省略概率为零的编号，概率之和为1。'
    else:
        output = schema
    payload = {
        "messages": [{"role": "user", "content": json.dumps(
            {"state": state, "questions": question, "response_schema": output,
             "sum(probabilities)": 1}, ensure_ascii=False)}],
        "response_format": {"type": "json_schema", "json_schema": {
            "name": "probabilities", "strict": True, "schema": schema}},
        "temperature": 0, "max_tokens": 8 + 8 * len(criteria) if compact else 64 + 32 * len(criteria),
    }

    def parse(content):
        try:
            answer = json.loads(content)
        except (ValueError, TypeError):
            return None
        if compact:
            probs = answer.get("probabilities") if isinstance(answer, dict) else None
            if not isinstance(probs, dict) or not probs.keys() <= keys.keys():
                return None
            # Omitted entries contribute zero. Never redistribute missing mass.
            answer = {"probabilities": {key: probs.get(i, 0) for i, key in keys.items()}}
        dist = _systemone_choice({"answers": {name: answer}}, name, values)
        return dist if dist and math.isclose(sum(dist.values()), 1, abs_tol=0.01) else None

    return payload, parse


def _glm_accounts():
    from common.stage_decision import requested, enabled
    if requested():
        return (["aliyun_c_vl"] if enabled() and "aliyun_c_vl" not in _DISABLED_ACCOUNTS
                and all((v or "").strip() for v in _provider_config("aliyun_c_vl")) else [])
    if not glm_choice_enabled():
        return []
    return [account for account in ("aliyun_a_vl", "aliyun_c_vl", ALIYUN_B_DECISION_PAIR[0])
            if account not in _DISABLED_ACCOUNTS and all((v or "").strip() for v in _provider_config(account))]


async def local_choice(state, choices, *, name, timeout):
    return await _typed_choice(state, choices, name, timeout, None)


async def _typed_choice(state, choices, name, timeout, account):
    # Indexed action keys biased the 8B toward NEED_CLARIFY. Keep named actions.
    payload, parse = _choice_request(state, choices, name, compact=not account and name == "intent")
    pair = None
    source = "local"
    if account:
        pair = (account, "glm-5.4")
        source = "glm_" + account.split("_")[1]
        payload["max_tokens"] = 1536
    elif decision_cloud_enabled():
        pair = _LOCAL_PAIR
    token = _CHOICE_PAIR.set(pair)
    try:
        body = await call_chain(SLOT.DECISION, payload, timeout=timeout, total_timeout=timeout,
                                content_validator=lambda text: None if parse(text) else "bad_distribution")
    finally:
        _CHOICE_PAIR.reset(token)
    dist = parse(_extract_content(body))
    if not dist:
        raise LLMChainExhausted("decision", ["bad_distribution"])
    if account:
        logger.info("decision choice name=%s source=%s", name, source)
    return DecisionChoiceDistribution(dist, source)


def _reserve_stage_decision() -> float:
    from common.stage_decision import enabled, remaining_s, reserve, timeout_s
    if not enabled() or not _glm_accounts():
        raise LLMChainExhausted("stage_decision", ["stage_decision_not_configured"])
    try:
        budget = remaining_s(timeout_s())
        reserve()
        return remaining_s(budget)
    except RuntimeError as exc:
        raise LLMChainExhausted("stage_decision", [str(exc)]) from exc


async def call_stage_shortlist(payload, content_validator):
    """Scope the reserved GLM pair to this shortlist, never to general DECISION traffic."""
    budget = _reserve_stage_decision()
    token = _CHOICE_PAIR.set(STAGE_DECISION_PAIR)
    try:
        return await call_chain(SLOT.DECISION, {**payload, "max_tokens": 1536},
                                timeout=budget, total_timeout=budget, content_validator=content_validator)
    finally:
        _CHOICE_PAIR.reset(token)


async def call_aliyun_decision_choice(
    state: str,
    choices: List[Tuple[str, str]],
    *,
    name: str = "intent",
    timeout: float = 2.0,
) -> Dict[str, float]:
    """B/C 工作空间可用时优先。独立开关启用后再试 GLM A/C/B，最后回到本地。

    timeout 是所有尝试共用的预算。
    """
    from common.stage_decision import requested
    if requested():
        budget = _reserve_stage_decision()
        try:
            return await _typed_choice(state, choices, name, budget, STAGE_DECISION_PAIR[0])
        except RuntimeError as exc:
            raise LLMChainExhausted("stage_decision", [str(exc)]) from exc
    cloud = decision_cloud_enabled()
    if not cloud and (not glm_choice_enabled() or name not in ("intent", "act")):
        return await local_choice(state, choices, name=name, timeout=timeout)
    from common.ai_level_context import configured_chain
    if configured_chain("decision") is not None:
        if not cloud:
            return await local_choice(state, choices, name=name, timeout=timeout)
        raise LLMChainExhausted("aliyun_decision", ["native: configured_chain"])
    values = [v for v, _d in choices]
    if not values or len(set(values)) != len(values):
        raise ValueError("decision choices must be non-empty and unique")
    errors: List[str] = []
    deadline = time.monotonic() + timeout
    for pair in ALIYUN_DECISION_PAIRS if cloud else ():
        left = deadline - time.monotonic()
        if left <= 0:
            errors.append(f"{pair[0]}/{pair[1]}: timeout")
            break
        try:
            request = _call_aliyun_decision_pair(pair, state, choices, name=name, timeout=left)
            result = await asyncio.wait_for(request, left) if glm_choice_enabled() else await request
            return DecisionChoiceDistribution(result, 'b' if pair == ALIYUN_B_DECISION_PAIR else 'c')
        except LLMChainExhausted as ex:
            errors.extend(ex.errors if getattr(ex, "errors", None) else [str(ex)])
        except asyncio.TimeoutError:
            if not glm_choice_enabled():
                raise
            errors.append(f"{pair[0]}: timeout")
    if glm_choice_enabled():
        # Preserve half of short budgets (the default is 2s), up to 2s for local.
        reserve = min(2.0, timeout / 2)
        for account in _glm_accounts():
            left = deadline - time.monotonic()
            hop = min(left / 2, left - reserve)
            if hop <= 0:
                break
            try:
                return await asyncio.wait_for(_typed_choice(state, choices, name, hop, account), hop)
            except LLMChainExhausted as ex:
                errors.extend(ex.errors)
            except asyncio.TimeoutError:
                errors.append(f"{account}: timeout")
        left = deadline - time.monotonic()
        if left > 0:
            try:
                return await asyncio.wait_for(local_choice(state, choices, name=name, timeout=left), left)
            except asyncio.TimeoutError:
                errors.append("local: timeout")
    raise LLMChainExhausted("aliyun_decision", errors)


async def _call_aliyun_decision_pair(
    pair: Tuple[str, str],
    state: str,
    choices: List[Tuple[str, str]],
    *,
    name: str = "intent",
    timeout: float = 2.0,
) -> Dict[str, float]:
    """单选题交给阿里云 decision-model, 返回每个选项的概率。

    ``state`` 是要外发的正文(身份行 + 上文 + 用户原话 + 候选清单), 先经共享客户端**同一个脱敏出口**
    (与 Luna / chat 链同一套规则); ``choices`` = [(选项值, 说明)], 说明是我们自己的功能目录文字。
    接口不认问题级说明字段, 规则只能写进选项说明(实测)。

    失败一律抛 :class:`LLMChainExhausted`(调用方走下一跳), ⛔ 不编概率、不默认第一项。
    护栏与 Luna 同一套: `_refuse_reason` / 熔断 / 额度跳过 / 空 key; 外加 B 每 worker 并发上限(默认 8), 满载立即回退。
    429 = 限流: 进熔断(连续 2 次 → 60 秒跳过); 带额度耗尽特征的 403/429 → 长跳过(`_is_quota_exhausted`)。
    ``timeout`` 含排队等并发名额的时间。
    """
    slot_label = "aliyun_decision"
    if _account_disabled(pair[0], "decision"):
        raise LLMChainExhausted(slot_label, ["provider_disabled"])
    from common.ai_level_context import configured_chain
    if configured_chain("decision") is not None:
        raise LLMChainExhausted(slot_label, ["native: configured_chain"])
    account, model = pair
    cb_key = f"{account}/{model}"
    if not _in_decision_allowlist(pair):
        raise LLMChainExhausted(slot_label, [f"{cb_key}: not_allowlisted"])
    url = (os.getenv(_ALIYUN_DECISION_URL_ENVS[pair]) or "").strip()
    if not url:
        raise LLMChainExhausted(slot_label, [f"{cb_key}: not_configured"])
    refuse = _refuse_reason(account, model, workspace=True)
    if refuse:
        raise LLMChainExhausted(slot_label, [f"{cb_key}: {refuse}"])
    if _cb_should_skip(cb_key):
        raise LLMChainExhausted(slot_label, [f"{account}: cb_open"])
    if pair != ALIYUN_B_DECISION_PAIR and _quota_should_skip(cb_key):
        raise LLMChainExhausted(slot_label, [f"{cb_key}: quota_skip"])
    _base_url, api_key = _provider_config(account)
    if not api_key:
        errors: List[str] = []
        _note_empty_key("llm_router_aliyun_decision", account, errors)
        raise LLMChainExhausted(slot_label, errors or [f"{cb_key}: empty_key"])
    values = [v for v, _d in choices]
    if not values or len(set(values)) != len(values):
        raise ValueError("decision choices must be non-empty and unique")

    names_token = await prefetch_names_for_request()
    from common.llm_metrics import begin_level_candidate, finish_level_candidate
    candidate_usage = begin_level_candidate()
    accepted = False
    try:
        client = _client_for(account)
        redacted, _tokens = await client.redact_chat_payload(
            {"model": model, "messages": [{"role": "user", "content": state}]})
        clean_state = "\n".join(str(m.get("content") or "") for m in redacted["messages"])
        body = {"model": model, "state": clean_state,
                "questions": {name: {"type": "choice", "criteria": {v: d for v, d in choices}}}}

        async def _send():
            if pair != ALIYUN_B_DECISION_PAIR:
                loop_id = id(asyncio.get_running_loop())
                sem_c = _ALIYUN_C_DECISION_SEMAPHORES.get(loop_id)
                if sem_c is None:
                    _ALIYUN_C_DECISION_SEMAPHORES.clear()
                    try:
                        limit = max(1, int((os.getenv(ALIYUN_C_DECISION_MAX_INFLIGHT_ENV) or "2").strip() or 2))
                    except ValueError:
                        limit = 2
                    sem_c = _ALIYUN_C_DECISION_SEMAPHORES[loop_id] = asyncio.Semaphore(limit)
                async with sem_c:
                    return await client.post(url, headers=_auth_headers(account, api_key), json=body,
                                             timeout=httpx.Timeout(timeout))
            sem = _aliyun_decision_semaphore()
            if sem.locked():
                raise LLMChainExhausted(slot_label, [f"{cb_key}: busy"])
            await sem.acquire()
            try:
                return await client.post(url, headers=_auth_headers(account, api_key), json=body,
                                         timeout=httpx.Timeout(timeout))
            finally:
                sem.release()
        try:
            with routed_send(account, url, decision=True):
                resp = await asyncio.wait_for(_send(), timeout=timeout)
        except (EgressRedactionError, LLMChainExhausted):
            raise
        except asyncio.TimeoutError:
            _cb_record_failure(cb_key)
            raise LLMChainExhausted(slot_label, [f"{cb_key}: timeout"])
        except Exception as e:  # noqa: BLE001
            _cb_record_failure(cb_key)
            raise LLMChainExhausted(slot_label, [f"{cb_key}: {type(e).__name__}"])
        if not (200 <= resp.status_code < 300):
            if pair == ALIYUN_B_DECISION_PAIR and (resp.status_code == 403 or _is_quota_exhausted(resp.status_code, resp.text)):
                global _B_DECISION_QUOTA_LAST_ALERT
                now = time.monotonic()
                if _B_DECISION_QUOTA_LAST_ALERT is None or now - _B_DECISION_QUOTA_LAST_ALERT >= 60:
                    _B_DECISION_QUOTA_LAST_ALERT = now
                    logger.error("B_DECISION_QUOTA_ALERT status=%s", resp.status_code)
                raise LLMChainExhausted(slot_label, [f"{cb_key}: quota {resp.status_code}"])
            _cb_record_failure(cb_key)
            if _is_quota_exhausted(resp.status_code, resp.text):
                _quota_record_exhausted(cb_key)
                raise LLMChainExhausted(slot_label, [f"{cb_key}: quota {resp.status_code}"])
            if resp.status_code == 429:
                logger.warning(f"[llm_router] aliyun decision rate limited (429): {resp.text[:200]}")
                raise LLMChainExhausted(slot_label, [f"{cb_key}: rate_limited"])
            logger.error(f"[llm_router] aliyun decision http {resp.status_code}: {resp.text[:200]}")
            raise LLMChainExhausted(slot_label, [f"{cb_key}: http {resp.status_code}"])
        try:
            parsed = resp.json()
        except ValueError:
            parsed = {}
        dist = _systemone_choice(parsed, name, values)
        if dist is None:
            _cb_record_failure(cb_key)
            raise LLMChainExhausted(slot_label, [f"{cb_key}: invalid_choice_distribution"])
        _cb_record_success(cb_key)
        _quota_record_success(cb_key)
        usage = parsed.get("usage") or {}
        _log_cache_and_record_budget(slot_label, account, model, {"usage": {
            "prompt_tokens": usage.get("input_tokens") or 0,
            "completion_tokens": usage.get("output_tokens") or 0}})
        _note_served(account, model)
        logger.info(f"[llm_router] aliyun decision OK via {cb_key} ({parsed.get('latency_ms')}ms model)")
        accepted = True
        return dist
    finally:
        finish_level_candidate(candidate_usage, accepted=accepted)
        reset_prefetched_names(names_token)


# ---------------------------------------------------------------------------
# Streaming variant (Apr 25 2026, E2a)
# ---------------------------------------------------------------------------

def is_complete_finish_reason(reason: Optional[str]) -> bool:
    """Return whether the provider explicitly ended a final answer normally."""
    return reason in ("stop", "end_turn", "stop_sequence")


async def call_chain_stream(
    slot: SLOT,
    payload: Dict[str, Any],
    chain: Optional[List[str]] = None,
    timeout: Optional[float] = None,
    *,
    include_completion: bool = False,
    first_content_timeout: Optional[float] = None,
) -> AsyncIterator[Dict[str, Any]]:
    """见 ``_call_chain_stream_attempts``; 与 ``call_chain`` 一样先查好保密产品名, 查不了就不发。"""
    _check_request_policy(slot, payload, chain)
    if timeout is None:
        timeout = insights_stream_timeout(45.0) if slot is SLOT.INSIGHTS else 45.0
    names_token = await prefetch_names_for_request()
    try:
        async for event in _call_chain_stream_attempts(
            slot, payload, chain, timeout, include_completion=include_completion,
            first_content_timeout=first_content_timeout,
        ):
            yield event
    finally:
        try:
            reset_prefetched_names(names_token)
        except ValueError:
            pass  # 生成器在别的上下文里被关闭 (消费方提前丢弃): 那个上下文里本来就没有这次的预取


async def _call_chain_stream_attempts(
    slot: SLOT,
    payload: Dict[str, Any],
    chain: Optional[List[str]] = None,
    timeout: float = 45.0,
    *,
    include_completion: bool = False,
    first_content_timeout: Optional[float] = None,
) -> AsyncIterator[Dict[str, Any]]:
    """Streaming variant of call_chain — yields token deltas with provider fallback.

    Per-call timeout: 45s default (Apr 28 2026 optimization, was 180s).
    Streaming completion can take longer than non-streaming (token-by-token),
    so cap is higher than call_chain. Worst-case 4-provider chain = 180s.
    Mid-stream timeouts after first delta still propagate (no retry by design).

    The payload's `model` field is OVERWRITTEN per-provider based on SLOT_MODELS.
    `stream=True` is forced. Other fields preserved.

    Yielded events:
      - {"type": "delta", "text": "..."}  — many events, one per content chunk
      - {"type": "usage", "tokens": N}    — at most one event, when upstream
                                            reports usage on the final [DONE]
                                            (requires stream_options.include_usage)

    Fallback semantics: provider-level fallback occurs ONLY before the first
    delta has been yielded. Once we've started streaming content from a
    provider, mid-stream errors are propagated as a final delta(text=err)
    + StopIteration to keep the SSE contract intact (caller has already
    sent partial output). This matches existing behavior of the surfaces
    being migrated.

    Pre-stream failures (HTTP error from response.raise_for_status, 403/429,
    timeout connecting, or connection error) trigger fallback to next provider.

    Raises RuntimeError if all providers exhaust BEFORE any delta is yielded.
    """
    from common.ai_level_context import configured_chain
    level_chain = configured_chain(slot.value)
    slot_chain = _request_chain(slot, level_chain)
    if chain is not None:
        slot_chain = [(ac, m) for (ac, m) in slot_chain if ac in chain]
    if not slot_chain:
        if _requires_27b(slot):
            raise _exhausted(slot, ["no_candidates"], empty_chain=True)
        raise RuntimeError(
            f"[llm_router_stream] All providers exhausted for {slot.value}: "
            f"{_no_candidates_reason(slot, chain, 'llm_router_stream')}"
        )
    # SLOT_MODELS order is resolved at request time by _build_chain (expiry-first
    # stable sort); this function does not re-sort it either — see call_chain above.
    client = get_llm_http_client()
    errors: List[str] = []
    payload = {**payload, "stream": True}

    # When stream_options is missing the upstream may not report usage.
    # Add include_usage opportunistically — most upstreams ignore unknown
    # flags. AgentOrchestrator already sets this; chat path does not need it.
    payload.setdefault("stream_options", {"include_usage": True})

    queue_left = _LOCAL_QUEUE_SECONDS
    chain_started = time.monotonic()
    local_insights = slot is SLOT.INSIGHTS and _requires_27b(slot)
    total_deadline = None
    if local_insights:
        total_deadline = asyncio.get_running_loop().time() + _insights_stream_total()
    for account, model in slot_chain:
        if total_deadline is not None and asyncio.get_running_loop().time() >= total_deadline:
            errors.append(f"{account}/{model}: total_timeout")
            break
        # The dedicated chart gateway produces a complete JSON plan.
        if account == _AURORA_CHART_PAIR[0]:
            errors.append(f"{account}/{model}: non_stream_only")
            continue
        if not model:
            continue
        attempt_27b = None
        if account == _AURORA_ACCOUNT or (account, model) == _LOCAL_27B_PAIR:
            attempt_27b = _local_27b_attempt_budget(
                slot, time.monotonic() - chain_started, stream=True,
                first_content_timeout=first_content_timeout,
            )
            if attempt_27b <= 0:
                logger.info("[llm_router_stream] slot=%s %s/%s skipped_27b_late", slot.value, account, model)
                errors.append(f"{account}/{model}: skipped_27b_late")
                continue
        # ⛔ Unified billing-safety gate — SAME _refuse_reason as call_chain. This
        # path historically LACKED the expiry gate (billing-audit CRITICAL 3); now
        # unified via one helper so the two paths cannot drift.
        _refuse = (_configured_candidate_refusal(slot, account, model) if level_chain is not None else None)
        _refuse = _refuse or _slot_refuse_reason(slot, account, model)
        if _refuse:
            logger.error(
                f"[llm_router_stream] slot={slot.value} refusing {account}/{model} "
                f"({_refuse}) — protecting billing"
            )
            errors.append(f"{account}/{model}: {_refuse}")
            continue
        quota_key = f"{account}/{model}"
        # Long INSIGHTS prefill failures must not trip CHAT (including
        # streaming CHAT) or non-stream calls. Quota remains model-wide.
        cb_key = quota_key
        if local_insights and account in (_LOCAL_ACCOUNT, _AURORA_ACCOUNT):
            cb_key = f"{quota_key}/insights-stream"

        # Circuit breaker — skip this (account,model) if in cooldown after CB_THRESHOLD fails
        if _cb_should_skip(cb_key):
            logger.info(
                f"[llm_router_stream] slot={slot.value} skipping {account}/{model} "
                f"(circuit breaker open, cooldown {_cb_limits(cb_key)[1]}s)"
            )
            errors.append(f"{account}: cb_open")
            continue

        # Quota-exhaustion skip — see call_chain. Skip a known-exhausted model
        # for QUOTA_SKIP_TTL instead of re-probing it every request.
        if _quota_should_skip(quota_key):
            logger.info(
                f"[llm_router_stream] slot={slot.value} skipping {account}/{model} "
                f"(quota-exhausted, re-probe after TTL)"
            )
            errors.append(f"{account}/{model}: quota_skip")
            continue

        base_url, api_key = _provider_config(account)
        if not api_key:
            _note_empty_key("llm_router_stream", account, errors)
            continue

        req_payload = _apply_slot_params(
            slot, account, model,
            _normalize_payload_for_provider({**payload, "model": model}, account),
        )
        headers = _auth_headers(account, api_key)
        client = _client_for(account)
        holds_local = False
        if account in (_LOCAL_ACCOUNT, _AURORA_ACCOUNT):
            gate = (account, _INSIGHTS_STREAM_GATE if local_insights else model)
            queued = attempt_27b is not None and _requires_27b(slot)
            before = asyncio.get_running_loop().time()
            wait = (min(queue_left, _local_chain_limit(slot, stream=True) - (time.monotonic() - chain_started))
                    if queued else 0)
            if total_deadline is not None:
                wait = min(wait, total_deadline - before)
            acquired = await _local_acquire(gate, wait=wait, cb_key=cb_key)
            after = asyncio.get_running_loop().time()
            queue_left -= after - before
            if not acquired:
                errors.append(f"{account}/{model}: local_busy")
                continue
            if queued:
                attempt_27b = _local_27b_attempt_budget(
                    slot, time.monotonic() - chain_started, stream=True,
                    first_content_timeout=first_content_timeout,
                )
                if attempt_27b <= 0 or (total_deadline is not None and after >= total_deadline):
                    _local_release(gate)
                    errors.append(f"{account}/{model}: local_busy")
                    continue
            holds_local = True
        # Anthropic: redact the chat-shaped payload here (same choke point), translate, and stream
        # /v1/messages; the shared client treats that URL as passthrough, so we hold the egress
        # tokens ourselves for the StreamRestorer below.
        is_anthropic = account == "anthropic"
        stream_url = f"{base_url}/chat/completions"
        stream_body: Dict[str, Any] = req_payload
        held_tokens: Optional[dict] = None
        stream_in = stream_out = 0
        if is_anthropic:
            try:
                redacted, held_tokens = await client.redact_chat_payload(req_payload)
                stream_body = _anthropic_request(
                    redacted, model,
                    thinking_off_wanted=(_SLOT_PARAMS.get(slot) or {}).get("enable_thinking") is False)
            except EgressRedactionError:
                raise
            except _UntranslatableRequest:
                errors.append(f"{account}/{model}: untranslatable")
                continue
            stream_url = f"{base_url}/v1/messages"

        first_delta_yielded = False
        frame_seen = reasoning_seen = False
        loop = asyncio.get_running_loop()
        started = loop.time()

        def log_first(kind: str) -> None:
            logger.info("[llm_router_stream] first_%s slot=%s elapsed_ms=%d",
                        kind, slot.value, round((loop.time() - started) * 1000))

        stream_error_text = ""
        restorer: Optional[StreamRestorer] = None
        try:
            logger.debug(f"[llm_router_stream] slot={slot.value} try {account}/{model}")
            request_timeout = timeout
            if holds_local:
                cap = attempt_27b if _requires_27b(slot) else _LOCAL_ATTEMPT_TIMEOUT_S
                request_timeout = min(timeout, cap)
            # Bound headers and first content together. After content begins, retain
            # the existing per-read timeout and partial-result behavior.
            read_deadline = total_deadline
            if attempt_27b is not None:
                if local_insights and first_content_timeout is not None:
                    request_timeout = attempt_27b
                read_deadline = started + min(request_timeout, attempt_27b)
                if total_deadline is not None:
                    read_deadline = min(read_deadline, total_deadline)
            async with AsyncExitStack() as stream:
                async with asyncio.timeout_at(read_deadline):
                    with routed_send(account, stream_url, decision=slot is SLOT.DECISION):
                        resp = await stream.enter_async_context(client.stream(
                            "POST", stream_url, headers=headers, json=stream_body,
                            timeout=httpx.Timeout(request_timeout),
                        ))
                # Pre-stream error branch — fallback before content yielded
                if resp.status_code >= 400:
                    async with asyncio.timeout_at(read_deadline):
                        body_text = (await resp.aread()).decode("utf-8", errors="replace")
                    _cb_record_failure(cb_key)
                    fails = _CB_FAILURES.get(cb_key, 0)
                    if _is_quota_exhausted(resp.status_code, body_text):
                        _quota_record_exhausted(quota_key)
                        logger.warning(
                            f"[llm_router_stream] slot={slot.value} {account}/{model} "
                            f"quota exhausted (status={resp.status_code}, "
                            f"cb_fails={fails}/{_cb_limits(cb_key)[0]}), skip {QUOTA_SKIP_TTL/3600:.0f}h, falling back"
                        )
                        errors.append(f"{account}/{model}: quota {resp.status_code}")
                        continue
                    logger.error(
                        f"[llm_router_stream] slot={slot.value} {account}/{model} "
                        f"error status={resp.status_code} (cb_fails={fails}/{_cb_limits(cb_key)[0]}): "
                        f"{body_text[:200]}"
                    )
                    errors.append(f"{account}/{model}: http {resp.status_code}")
                    continue

                logger.info(f"[llm_router_stream] slot={slot.value} streaming via {account}/{model}")

                # 发出去的代号 (公司名 / 人名 / 号码 / 保密产品名) 边收边换回真名; 代号可能被拆在两段增量里
                restorer = StreamRestorer((held_tokens or {}) if is_anthropic else current_egress_tokens())

                finish_reason = None
                protocol_done = False
                lines = resp.aiter_lines()
                while True:
                    if read_deadline is None:
                        line = await anext(lines, None)
                    else:
                        async with asyncio.timeout_at(read_deadline):
                            line = await anext(lines, None)
                        # Buffered SSE lines can return without yielding to the timer.
                        if asyncio.get_running_loop().time() >= read_deadline:
                            raise asyncio.TimeoutError
                    if line is None:
                        break
                    line = line.strip()
                    if not line:
                        continue
                    # OpenAI SSE format: "data: {...}" or "data:{...}"
                    if line.startswith("data:"):
                        data_str = line[5:].strip()
                    elif line.startswith("data: "):
                        data_str = line[6:]
                    else:
                        continue

                    if not frame_seen:
                        log_first("frame")
                        frame_seen = True
                    if data_str == "[DONE]":
                        protocol_done = True
                        break
                    try:
                        obj = json.loads(data_str)
                    except json.JSONDecodeError:
                        continue

                    if is_anthropic:
                        if not reasoning_seen and (obj.get("delta") or {}).get("thinking"):
                            log_first("reasoning")
                            reasoning_seen = True
                        text, usage_update, err_label = _anthropic_stream_event(obj)
                        if usage_update:
                            stream_in = usage_update.get("input", stream_in)
                            stream_out = usage_update.get("output", stream_out)
                        if err_label:
                            stream_error_text = json.dumps({"type": err_label}, ensure_ascii=False)
                            if first_delta_yielded:
                                from common.llm_metrics import mark_level_stream_incomplete
                                mark_level_stream_incomplete()
                                rest = restorer.flush()
                                if rest:
                                    yield {"type": "delta", "text": rest}
                                return
                            break
                        if text:
                            if not first_delta_yielded:
                                log_first("content")
                                _note_served(account, model)
                            first_delta_yielded = True
                            ready = restorer.push(text)
                            if ready:
                                yield {"type": "delta", "text": ready}
                        if obj.get("type") == "message_delta":
                            finish_reason = (obj.get("delta") or {}).get("stop_reason") or finish_reason
                        if obj.get("type") == "message_stop":
                            protocol_done = True
                            break
                        continue

                    upstream_error = _extract_upstream_error(obj)
                    if upstream_error:
                        stream_error_text = json.dumps(
                            obj.get("error"), ensure_ascii=False,
                        )
                        if first_delta_yielded:
                            logger.warning(
                                f"[llm_router_stream] {account}/{model} "
                                f"mid-stream error body ({upstream_error}) — "
                                "preserving partial result"
                            )
                            rest = restorer.flush()
                            if rest:
                                yield {"type": "delta", "text": rest}
                            return
                        break

                    choices = obj.get("choices") or []
                    if choices:
                        finish_reason = choices[0].get("finish_reason") or finish_reason
                        delta = choices[0].get("delta") or {}
                        if not reasoning_seen and any(
                            delta.get(k) for k in ("reasoning", "reasoning_content", "thinking")
                        ):
                            log_first("reasoning")
                            reasoning_seen = True
                        content = delta.get("content")
                        if content:
                            read_deadline = total_deadline
                            if not first_delta_yielded:
                                log_first("content")
                                _note_served(account, model)
                            first_delta_yielded = True
                            ready = restorer.push(content)
                            if ready:
                                yield {"type": "delta", "text": ready}

                    usage = obj.get("usage")
                    if usage:
                        total = int(usage.get("total_tokens") or 0)
                        # Apr 27 2026 (F8 audit): log cache hit on streaming
                        # path so prod cache behavior is observable.
                        # DeepSeek emits prompt_tokens_details.cached_tokens
                        # AND prompt_cache_hit_tokens; DashScope emits
                        # prompt_tokens_details.cached_tokens. Read both.
                        prompt_total = int(usage.get("prompt_tokens") or 0)
                        details = usage.get("prompt_tokens_details") or {}
                        cached = int(
                            details.get("cached_tokens")
                            or usage.get("prompt_cache_hit_tokens")
                            or 0
                        )
                        completion = int(usage.get("completion_tokens") or 0)
                        if prompt_total > 0:
                            pct = 100 * cached // prompt_total if cached else 0
                            logger.info(
                                f"[cache] slot={slot.value} via {account}/{model}: "
                                f"prompt={prompt_total} cached={cached} ({pct}%) "
                                f"completion={completion}"
                            )
                        # 真实记账流式 usage (钩子抓不到, 否则记成 0-token)
                        try:
                            from common.llm_metrics import record_stream_usage
                            # missing prompt/completion field = unknown (None), not 0 (AI audit L2)
                            record_stream_usage(
                                account, model,
                                None if usage.get("prompt_tokens") is None else prompt_total,
                                None if usage.get("completion_tokens") is None else completion,
                                total or (prompt_total + completion),
                            )
                        except Exception as _e:
                            logger.debug(f"[llm_router_stream] usage record skipped: {_e}")
                        if total:
                            yield {"type": "usage", "tokens": total}
                rest = restorer.flush()
                if rest:
                    yield {"type": "delta", "text": rest}
                if is_anthropic and (stream_in or stream_out):
                    # Messages 流的用量分在 message_start / message_delta 两个事件里, 收齐后一次记账
                    try:
                        from common.llm_metrics import record_stream_usage
                        record_stream_usage(account, model, stream_in, stream_out, stream_in + stream_out)
                    except Exception as _e:
                        logger.debug(f"[llm_router_stream] usage record skipped: {_e}")
                    yield {"type": "usage", "tokens": stream_in + stream_out}
                if not first_delta_yielded:
                    from common.llm_metrics import mark_level_stream_incomplete
                    mark_level_stream_incomplete()
                    _cb_record_failure(cb_key)
                    if stream_error_text and _is_quota_exhausted(200, stream_error_text):
                        _quota_record_exhausted(quota_key)
                        errors.append(f"{account}/{model}: quota_error_body")
                    else:
                        errors.append(
                            f"{account}/{model}: "
                            f"{'error_body' if stream_error_text else 'empty_stream'}"
                        )
                    logger.warning(
                        f"[llm_router_stream] slot={slot.value} {account}/{model} "
                        "ended before any content delta — falling back"
                    )
                    continue
                # Successful stream — record CB success and return
                _cb_record_success(cb_key)
                _local_busy_clear(cb_key)
                _quota_record_success(quota_key)
                normal = (is_complete_finish_reason(finish_reason)
                          and (not is_anthropic or protocol_done)
                          and not stream_error_text)
                if not normal:
                    from common.llm_metrics import mark_level_stream_incomplete
                    mark_level_stream_incomplete()
                if _requires_27b(slot):
                    logger.info("[local-result] slot=%s served_by=%s/%s", slot.value, account, model)
                if include_completion and normal:
                    yield {"type": "complete", "finish_reason": finish_reason}
                return

        except (asyncio.TimeoutError, httpx.TimeoutException):
            if first_delta_yielded:
                # Mid-stream errors don't trip CB (we got partial value from this provider)
                logger.warning(
                    f"[llm_router_stream] {account}/{model} mid-stream timeout — "
                    "propagating partial result (no fallback)"
                )
                # 攒着的半个代号 / 尾巴照样换回发出去 (以前直接丢了)
                rest = restorer.flush() if restorer is not None else ""
                if rest:
                    yield {"type": "delta", "text": rest}
                return
            _cb_record_failure(cb_key)
            fails = _CB_FAILURES.get(cb_key, 0)
            logger.warning(
                f"[llm_router_stream] {account}/{model} pre-stream timeout, "
                f"falling back (cb_fails={fails}/{_cb_limits(cb_key)[0]})"
            )
            errors.append(f"{account}/{model}: timeout")
            continue
        except EgressRedactionError:
            raise
        except Exception as e:
            if first_delta_yielded:
                # Mid-stream errors don't trip CB (we got partial value from this provider)
                logger.warning(
                    f"[llm_router_stream] {account}/{model} mid-stream exception {type(e).__name__}: {e} — "
                    "propagating partial result (no fallback)"
                )
                # 攒着的半个代号 / 尾巴照样换回发出去 (以前直接丢了)
                rest = restorer.flush() if restorer is not None else ""
                if rest:
                    yield {"type": "delta", "text": rest}
                return
            _cb_record_failure(cb_key)
            fails = _CB_FAILURES.get(cb_key, 0)
            logger.warning(
                f"[llm_router_stream] {account}/{model} pre-stream exception "
                f"(cb_fails={fails}/{_cb_limits(cb_key)[0]}): {e}"
            )
            errors.append(f"{account}/{model}: {type(e).__name__}")
            continue
        finally:
            if holds_local:
                _local_release(gate)

    if _requires_27b(slot):
        raise _exhausted(slot, errors)
    raise RuntimeError(
        f"[llm_router_stream] All providers exhausted for {slot.value}: {'; '.join(errors)}"
    )
