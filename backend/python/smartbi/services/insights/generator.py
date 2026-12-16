from __future__ import annotations
"""
InsightGenerator -- slim orchestrator.

Coordinates the pipeline:
  data_summarizer -> scenario_context -> prompt_builder -> llm_client -> statistical

All heavy logic lives in the sibling modules.
"""
import json
import logging
from typing import Any, Optional, List, Dict

import pandas as pd

from config import get_settings
from common.utils.json_parser import robust_json_parse
from services.context_extractor import ContextInfo

from common.llm_router import is_complete_finish_reason, text_with_finish_reason
from common.smartbi_analysis_cache import analysis_result, cached_response, result_key
from common.ai_output_language import DEFAULT_AI_LOCALE, output_prompt
from .answer_language import AnswerLanguageError, MESSAGES, business_names, require_language
from . import data_summarizer as ds
from . import scenario_context as sc
from . import prompt_builder as pb
from . import llm_client as llm
from common.llm_router import LocalModelBusy
from common.llm_client import EgressRedactionError, egress_refusal_message

# 洞察失败时给用户的固定说明 (异常细节只进服务端日志; 外发拒绝另有说明)
ANALYSIS_FAILED_MESSAGE = "分析生成失败，请稍后重试"
from .statistical import generate_statistical_insights
from .direction import CheckedStream, Directions

logger = logging.getLogger(__name__)
INSIGHT_PROMPT_VERSION = "smartbi-insight-v2-direction"
INSIGHT_MODEL_VERSION = "insights-routing-v1"


def _conclusion_frame(data):
    """Keep both verified and retained totals out of project comparisons and model facts."""
    from smartbi.services.upload_summary_rows import summary_rows

    frame = pd.DataFrame(data)
    found = summary_rows(frame)
    excluded = frame.index.take(list(found.positions)).union(found.retained_index(frame))
    return frame.drop(index=excluded).reset_index(drop=True) if len(excluded) else frame


class InsightGenerator:
    """AI-powered insight generation service."""

    # Re-export constants so existing code that reads them still works
    LLM_TIMEOUT_BASE = llm.LLM_TIMEOUT_BASE
    LLM_TIMEOUT_INCREMENT = llm.LLM_TIMEOUT_INCREMENT
    LLM_TIMEOUT_MAX = llm.LLM_TIMEOUT_MAX
    LLM_MAX_RETRIES = llm.LLM_MAX_RETRIES

    # Keep INSIGHT_TEMPLATES on the class for backward compat
    from .statistical import INSIGHT_TEMPLATES
    INSIGHT_TEMPLATES = INSIGHT_TEMPLATES  # noqa: F811

    def __init__(self, model_override: Optional[str] = None):
        self.settings = get_settings()
        self.model_override = model_override

    # ------------------------------------------------------------------
    # Properties kept for backward compatibility (used by chat.py etc.)
    # ------------------------------------------------------------------

    @property
    def client(self):
        from common.llm_client import get_llm_http_client
        return get_llm_http_client()

    @property
    def _active_model(self) -> str:
        return self.model_override or self.settings.llm_insight_model

    # ------------------------------------------------------------------
    # Main entry point (non-streaming)
    # ------------------------------------------------------------------

    async def generate_insights(
        self,
        data: List[dict],
        metrics: Optional[List[dict]] = None,
        analysis_context: Optional[str] = None,
        insight_types: Optional[List[str]] = None,
        max_insights: int = 5,
        context_info: Optional[ContextInfo] = None,
        upload_id: Optional[Any] = None,
        sheet_index: Optional[int] = None,
        *,
        cache_scope=None,
        locale: str = DEFAULT_AI_LOCALE,
        finalize=None,
    ) -> Dict[str, Any]:
        """`finalize` (optional) post-processes the model result BEFORE it is cached."""
        locale = cache_scope.locale if cache_scope is not None else locale
        key = self._result_key(cache_scope, "business-insight", data, metrics, analysis_context,
                               insight_types, max_insights, context_info, upload_id, sheet_index)

        async def produce():
            result = await self._generate_insights(data, metrics, analysis_context, insight_types,
                                                   max_insights, context_info, locale=locale)
            return finalize(result) if finalize is not None else result

        return await cached_response(
            key, produce,
            cacheable=lambda result: any(item.get("source") == "llm" for item in result.get("insights", [])),
        )

    def _result_key(self, scope, surface, data, metrics, context, types, limit, info, upload, sheet):
        columns = list(dict.fromkeys(key for row in data for key in row)) if scope is not None else None
        # Keep the original upload fingerprint and reuse v2 unless the conclusion lost rows.
        prompt_version = INSIGHT_PROMPT_VERSION
        if scope is not None and len(_conclusion_frame(data)) < len(data):
            prompt_version += ":detail-rows-v1"
        return result_key(scope, surface, (data, columns, metrics, types, limit, upload, sheet,
                                          info.to_prompt_text() if info else None, self._active_model),
                          prompt_version=prompt_version, model_version=INSIGHT_MODEL_VERSION,
                          question=context or "")

    async def _generate_insights(self, data, metrics, analysis_context, insight_types, max_insights, context_info,
                                 *, locale=DEFAULT_AI_LOCALE):
        """Generate business insights from *data*."""
        try:
            df = _conclusion_frame(data)

            if df.empty:
                return {
                    "success": True,
                    "insights": [],
                    "message": "No data available for analysis",
                }

            # Statistical insights (rule-based)
            stat_insights = Directions(df).checked(generate_statistical_insights(df, metrics))

            # LLM-enhanced insights
            if self.settings.llm_api_key:
                ai_insights = await self._generate_llm_insights(
                    df, metrics, stat_insights, analysis_context, context_info,
                    **({"locale": locale} if locale != DEFAULT_AI_LOCALE else {}),
                )
                insights = ai_insights
            else:
                insights = stat_insights

            # Filter by requested types
            if insight_types:
                insights = [i for i in insights if i.get("type") in insight_types]

            insights = insights[:max_insights]
            if locale != DEFAULT_AI_LOCALE:
                names = business_names(data)
                for insight in insights:
                    if insight.get("source") != "llm":
                        raise AnswerLanguageError
                    for field in ("text", "executive_summary", "recommendation"):
                        if insight.get(field):
                            require_language(insight[field], locale, names=names)

            result = {
                "success": True,
                "insights": insights,
                "totalGenerated": len(insights),
                "method": "llm" if any(item.get("source") == "llm" for item in insights) else "statistical",
            }

            return result

        except LocalModelBusy as exc:
            return {"success": False, "message": str(exc), "error": str(exc), "reason": exc.reason, "insights": []}
        except EgressRedactionError as e:
            logger.warning("Insight generation refused at LLM egress: %s", e)
            return {"success": False, "error": egress_refusal_message(e), "insights": []}
        except AnswerLanguageError:
            return {"success": False, "error": MESSAGES[locale]["unavailable"], "insights": []}
        except Exception as e:
            logger.error("Insight generation failed: %s", e, exc_info=True)
            # 不把异常原文回给前端 (复审 L2, 2026-10-29): 只有外发拒绝说明原样带出, 其余一律固定说明, 细节留在日志
            return {"success": False, "error": ANALYSIS_FAILED_MESSAGE, "insights": []}

    # ------------------------------------------------------------------
    # Streaming entry point
    # ------------------------------------------------------------------

    async def generate_insights_stream(
        self,
        data: List[dict],
        metrics: Optional[List[dict]] = None,
        analysis_context: Optional[str] = None,
        max_insights: int = 5,
        context_info: Optional[ContextInfo] = None,
        upload_id: Optional[Any] = None,
        sheet_index: Optional[int] = None,
        *,
        insight_types: Optional[List[str]] = None,
        cache_scope=None,
    ):
        if cache_scope is not None and cache_scope.locale != DEFAULT_AI_LOCALE:
            # Reuse the JSON route's completed validation and cache entry.
            result = await self.generate_insights(
                data, metrics, analysis_context, insight_types, max_insights, context_info,
                upload_id, sheet_index, cache_scope=cache_scope,
            )
            if result.get("reason") in ("local_busy", "local_unavailable"):
                yield {"event": "error", "data": json.dumps(result, ensure_ascii=False)}
                return
            yield self._done_event(result, {})
            return
        key = self._result_key(cache_scope, "business-insight", data, metrics, analysis_context,
                               insight_types, max_insights, context_info, upload_id, sheet_index)
        if cache_scope is not None and data:
            # The client can render verified rules before the model finishes.
            frame = _conclusion_frame(data)
            preview = Directions(frame).checked(generate_statistical_insights(frame, metrics))
            if insight_types:
                preview = [item for item in preview if item.get("type") in insight_types]
            if preview:
                yield {"event": "preview", "data": json.dumps({"insights": preview[:max_insights]},
                                                              ensure_ascii=False, default=str)}
        async with analysis_result(key) as cached:
            if cached.entry.hit:
                yield self._done_event(cached.entry.value, cached.response_fields)
                return
            async for event in self._generate_insights_stream(data, metrics, analysis_context, context_info):
                if event["event"] == "done":
                    result = json.loads(event["data"])
                    if result.get("method") in {"llm", "statistical"}:
                        items = result["insights"]
                        if insight_types:
                            items = [item for item in items if item.get("type") in insight_types]
                        items = items[:max_insights]
                        result.update(insights=items, totalGenerated=len(items))
                        if event.get("completed") and any(item.get("source") == "llm" for item in items):
                            await cached.store(result)
                    event = self._done_event(result, cached.response_fields)
                yield event

    @staticmethod
    def _done_event(result, cache_fields):
        return {"event": "done", "data": json.dumps({**result, **cache_fields}, ensure_ascii=False, default=str)}

    async def _generate_insights_stream(self, data, metrics, analysis_context, context_info):
        """Stream AI insights as SSE events.

        Yields ``'chunk'`` events with checked JSON strings, then a final ``'done'``
        event with parsed JSON.
        """
        if not self.settings.llm_api_key:
            yield {
                "event": "done",
                "data": json.dumps({"success": False, "error": "No LLM API key"}),
            }
            return

        try:
            df = _conclusion_frame(data)
            if df.empty:
                yield {
                    "event": "done",
                    "data": json.dumps({"success": True, "insights": []}),
                }
                return

            # P0 出境脱敏: 设置请求级脱敏 scope (流式: set 不取 reset, 镜像 _set_llm_caller —
            # 异步生成器跨 task 边界, reset 会报错; 请求级 task 隔离负责清理), 注册 df 敏感列
            # 真名 → choke point 出境占位; 输出再 restore 还原 (真名不出境, 数字/分析 0 损失).
            from common.llm_redactor import (
                begin_redaction_scope_no_reset, StreamRestorer, restore_obj,
            )
            _scope = begin_redaction_scope_no_reset()
            _scope.register_df(df)

            # Build prompt (same pipeline as non-streaming)
            data_summary = ds.prepare_data_summary(df)
            financial_metrics = sc.compute_financial_context(df)
            production_metrics = sc.compute_production_context(df)
            stat_digest = ds.compute_statistical_digest(df)
            kb_context = await sc.get_food_kb_context_with_timeout(df, timeout_secs=3.0)
            metrics_summary = ds.prepare_metrics_summary(metrics) if metrics else ""

            scenario = sc.detect_analysis_scenario(df)
            benchmark_text = pb.get_scenario_benchmarks(scenario)

            if scenario == 'restaurant_operations':
                try:
                    production_metrics = sc.compute_restaurant_context(df)
                except Exception as e:
                    logger.warning(
                        "_compute_restaurant_context failed (non-blocking): %s", e,
                    )

            excel_context = ""
            if context_info and context_info.has_content():
                excel_context = (
                    f"\n## 报表上下文信息（来自原始Excel）\n{context_info.to_prompt_text()}"
                )

            row_count = len(df)
            tier_cfg = pb.get_tiered_config(row_count)
            tier = tier_cfg["tier"]
            max_tokens = tier_cfg["max_tokens"]
            logger.info(
                "Streaming insight tier: %s (rows=%d, max_tokens=%d)",
                tier, row_count, max_tokens,
            )

            query_block = ""
            if analysis_context:
                query_block = (
                    f"\n## 核心任务（最高优先级）\n"
                    f"用户提出了具体问题：「{analysis_context}」\n"
                    f"你的所有分析必须围绕这个问题展开。\n"
                )
            prompt = pb.build_tiered_prompt(
                tier=tier,
                scenario=scenario,
                benchmark_text=benchmark_text,
                query_block=query_block,
                data_summary=data_summary,
                financial_metrics=financial_metrics,
                production_metrics=production_metrics,
                stat_digest=stat_digest,
                metrics_summary=metrics_summary,
                excel_context=excel_context,
                kb_context=kb_context,
            )

            directions = Directions(df)
            prompt += directions.prompt()
            system_role = pb.build_cacheable_system_prompt(tier, scenario)
            checked_stream = CheckedStream(directions)
            full_response = ""
            completion = llm.StreamCompletion()
            _restorer = StreamRestorer(_scope.placeholder_map)  # P0: 流式占位实时还原
            async for chunk in llm.call_llm_stream(
                prompt, system_role, max_tokens=max_tokens,
                model_override=self.model_override,
                completion=completion,
            ):
                full_response += chunk
                out = checked_stream.push(_restorer.push(chunk))
                if out:
                    yield {"event": "chunk", "data": out}
            tail = checked_stream.push(_restorer.flush()) + checked_stream.flush()
            if tail:
                yield {"event": "chunk", "data": tail}

            stat_insights = directions.checked(generate_statistical_insights(df, metrics))
            if not completion.completed:
                yield self._done_event({
                    "success": True,
                    "insights": stat_insights,
                    "totalGenerated": len(stat_insights),
                    "method": "statistical",
                    "incomplete": True,
                }, {})
                return
            parsed = restore_obj(
                self._parse_llm_insights(full_response, stat_insights),
                _scope.placeholder_map,
            )  # P0: 还原 done 事件里的真名
            from .fact_reconciler import reconcile_insights, overall_ratio_facts, overall_factory_facts
            # 阶段2 grounding: 调用方 metrics + Python 自算的整体口径比率 + 工厂生产指标
            parsed = reconcile_insights(
                parsed,
                (metrics or []) + overall_ratio_facts(df) + overall_factory_facts(df),
            )
            parsed = directions.checked(parsed)
            done_result = {
                "success": True,
                "insights": parsed,
                "totalGenerated": len(parsed),
                "method": "llm",
            }

            yield {
                "event": "done",
                "data": json.dumps(done_result, ensure_ascii=False, default=str),
                "completed": completion.completed,
            }

        except LocalModelBusy as exc:
            yield {"event": "error", "data": json.dumps(
                {"success": False, "message": str(exc), "error": str(exc)}, ensure_ascii=False)}
        except EgressRedactionError as e:
            logger.warning("Streaming insight refused at LLM egress: %s", e)
            yield {
                "event": "done",
                "data": json.dumps({"success": False, "error": egress_refusal_message(e)},
                                   ensure_ascii=False),
            }
        except Exception as e:
            logger.error("Streaming insight generation failed: %s", e, exc_info=True)
            yield {
                "event": "done",
                "data": json.dumps({"success": False, "error": ANALYSIS_FAILED_MESSAGE},
                                   ensure_ascii=False),  # 不回异常原文 (复审 L2)
            }

    # ------------------------------------------------------------------
    # Backward-compat delegates (used by chat.py)
    # ------------------------------------------------------------------

    async def generate_text_analysis(self, text: str, *, batch_cost: bool = False) -> str:
        return await llm.generate_text_analysis(
            text, model_override=self.model_override, batch_cost=batch_cost,
        )

    async def _call_llm_stream_text(
        self, prompt: str, system_role: Optional[str] = None,
        max_tokens: int = 3000, temperature: float = 0.4,
        *, completion: llm.StreamCompletion | None = None,
    ):
        async for chunk in llm.call_llm_stream_text(
            prompt, system_role,
            max_tokens=max_tokens, temperature=temperature,
            model_override=self.model_override,
            **({"completion": completion} if completion is not None else {}),
        ):
            yield chunk

    async def close(self):
        """No-op: shared client lifecycle managed by main.py lifespan."""

    # ------------------------------------------------------------------
    # Internal orchestration
    # ------------------------------------------------------------------

    async def _generate_llm_insights(
        self,
        df: pd.DataFrame,
        metrics: Optional[List[dict]],
        stat_insights: List[dict],
        context: Optional[str],
        context_info: Optional[ContextInfo] = None,
        *,
        locale=DEFAULT_AI_LOCALE,
    ) -> List[dict]:
        """Generate AI-powered insights using LLM, with tier-scaled prompt."""
        # P0 出境脱敏: 进入请求级脱敏 scope, 注册 df 敏感列真名 → choke point 出境时占位,
        # LLM 只看占位+数字; 输出再 restore 还原真名 (数字/分析 0 损失, 真名不出境).
        from common.llm_redactor import (
            redaction_scope, register_df_in_scope, restore_in_scope,
        )
        _redaction = redaction_scope()
        _redaction.__enter__()
        try:
            register_df_in_scope(df)
            row_count = len(df)
            tier_cfg = pb.get_tiered_config(row_count)
            tier = tier_cfg["tier"]
            max_tokens = tier_cfg["max_tokens"]
            logger.info(
                "Insight generation tier: %s (rows=%d, max_tokens=%d)",
                tier, row_count, max_tokens,
            )

            data_summary = ds.prepare_data_summary(df)
            financial_metrics = sc.compute_financial_context(df)
            production_metrics = sc.compute_production_context(df)
            metrics_summary = ds.prepare_metrics_summary(metrics) if metrics else ""

            scenario = sc.detect_analysis_scenario(df)
            logger.info("Detected analysis scenario: %s", scenario)

            if scenario == 'restaurant_operations':
                try:
                    production_metrics = sc.compute_restaurant_context(df)
                except Exception as e:
                    logger.warning(
                        "_compute_restaurant_context failed (non-blocking): %s", e,
                    )

            stat_digest = ds.compute_statistical_digest(df)
            kb_context = await sc.get_food_kb_context_with_timeout(df, timeout_secs=3.0)

            excel_context = ""
            if context_info and context_info.has_content():
                excel_context = (
                    f"\n## 报表上下文信息（来自原始Excel）\n{context_info.to_prompt_text()}\n"
                )

            benchmark_text = pb.get_scenario_benchmarks(scenario)

            query_block = ""
            if context:
                query_block = (
                    f"\n## 核心任务（最高优先级）\n"
                    f"用户提出了具体问题：「{context}」\n"
                    f"你的所有分析必须围绕这个问题展开。executive_summary 必须直接回答这个问题，"
                    f"insights 的每一条都必须与用户问题主题相关。\n"
                    f"禁止忽略用户问题而给出泛泛的财务综述。\n"
                )

            prompt = pb.build_tiered_prompt(
                tier=tier,
                scenario=scenario,
                benchmark_text=benchmark_text,
                query_block=query_block,
                data_summary=data_summary,
                financial_metrics=financial_metrics,
                production_metrics=production_metrics,
                stat_digest=stat_digest,
                metrics_summary=metrics_summary,
                excel_context=excel_context,
                kb_context=kb_context,
            )

            directions = Directions(df)
            prompt += directions.prompt()
            system_role = pb.build_cacheable_system_prompt(tier, scenario)
            if locale != DEFAULT_AI_LOCALE:
                system_role = output_prompt(system_role, locale)
            response, reason = await text_with_finish_reason(llm.call_llm(
                prompt, system_role,
                enable_thinking=False,
                max_tokens=max_tokens,
                model_override=self.model_override,
            ))
            if not is_complete_finish_reason(reason):
                return stat_insights
            parsed = restore_in_scope(self._parse_llm_insights(response, stat_insights))
            # 阶段2 grounding: 调用方 metrics + Python 自算的整体口径比率 (毛利率/净利率) 对账
            from .fact_reconciler import reconcile_insights, overall_ratio_facts, overall_factory_facts
            parsed = reconcile_insights(
                parsed,
                (metrics or []) + overall_ratio_facts(df) + overall_factory_facts(df),
            )
            return directions.checked(parsed)

        except (EgressRedactionError, LocalModelBusy):
            # 外发被拦: 不拿统计兜底冒充 AI 洞察 (还会被当成 method=llm 写进缓存), 抛给入口报错 (复审 H3)
            raise
        except Exception as e:
            logger.error("LLM insight generation failed: %s", e, exc_info=True)
            return stat_insights
        finally:
            _redaction.__exit__(None, None, None)

    # ------------------------------------------------------------------
    # Response parsing
    # ------------------------------------------------------------------

    @staticmethod
    def _parse_llm_insights(
        response: str,
        fallback_insights: List[dict],
    ) -> List[dict]:
        """Parse LLM response into structured insights with _meta envelope."""
        try:
            logger.debug("LLM raw response (first 200 chars): %s", response[:200])
            result = robust_json_parse(response, fallback=None)
            if result is None:
                logger.warning("Failed to parse LLM response as JSON")
                return fallback_insights

            insights = result.get("insights", [])

            valid_insights: List[dict] = []
            for insight in insights:
                if isinstance(insight, dict) and insight.get("text"):
                    parsed = {
                        "type": insight.get("type", "summary"),
                        "text": insight.get("text"),
                        "metric": insight.get("metric"),
                        "sentiment": insight.get("sentiment", "neutral"),
                        "importance": insight.get("importance", 5),
                        "recommendation": insight.get("recommendation"),
                        "source": "llm",
                    }
                    if insight.get("action_items"):
                        parsed["action_items"] = insight["action_items"]
                    if insight.get("title"):
                        parsed["title"] = insight["title"]
                    if insight.get("dimension"):
                        parsed["dimension"] = insight["dimension"]
                    if insight.get("confidence"):
                        parsed["confidence"] = insight["confidence"]
                    valid_insights.append(parsed)

            # Inject _meta insight
            executive_summary = result.get("executive_summary", "")
            risk_alerts = result.get("risk_alerts", [])
            opportunities = result.get("opportunities", [])
            sensitivity_analysis = result.get("sensitivity_analysis", [])

            if executive_summary or risk_alerts or opportunities:
                meta_insight = {
                    "type": "_meta",
                    "text": executive_summary,
                    "executive_summary": executive_summary,
                    "risk_alerts": risk_alerts,
                    "opportunities": opportunities,
                    "sensitivity_analysis": sensitivity_analysis,
                    "importance": 10,
                    "source": "llm",
                }
                valid_insights.insert(0, meta_insight)

            return valid_insights if valid_insights else fallback_insights

        except Exception as e:
            logger.error("Failed to parse LLM insights: %s", e)
            return fallback_insights

    # ------------------------------------------------------------------
    # Backward-compat: methods formerly accessed directly on the class
    # ------------------------------------------------------------------

    def _generate_statistical_insights(self, df, metrics):
        return generate_statistical_insights(df, metrics)

    def _detect_analysis_scenario(self, df):
        return sc.detect_analysis_scenario(df)

    def _get_scenario_system_role(self, scenario):
        return pb.get_scenario_system_role(scenario)

    def _get_scenario_benchmarks(self, scenario):
        return pb.get_scenario_benchmarks(scenario)

    def _compute_financial_context(self, df):
        return sc.compute_financial_context(df)

    def _compute_production_context(self, df):
        return sc.compute_production_context(df)

    def _compute_restaurant_context(self, df):
        return sc.compute_restaurant_context(df)

    def _build_cacheable_system_prompt(self, tier, scenario):
        return pb.build_cacheable_system_prompt(tier, scenario)

    @staticmethod
    def _get_tiered_config(row_count):
        return pb.get_tiered_config(row_count)

    def _build_tiered_prompt(self, *, tier, scenario, benchmark_text,
                             query_block, data_summary, financial_metrics,
                             production_metrics, stat_digest, metrics_summary,
                             excel_context, kb_context):
        return pb.build_tiered_prompt(
            tier=tier, scenario=scenario, benchmark_text=benchmark_text,
            query_block=query_block, data_summary=data_summary,
            financial_metrics=financial_metrics,
            production_metrics=production_metrics,
            stat_digest=stat_digest, metrics_summary=metrics_summary,
            excel_context=excel_context, kb_context=kb_context,
        )

    def _prepare_data_summary(self, df, field_meta=None, *, include_examples=True):
        return ds.prepare_data_summary(df, field_meta=field_meta, include_examples=include_examples)

    def _prepare_metrics_summary(self, metrics):
        return ds.prepare_metrics_summary(metrics)

    def _compute_statistical_digest(self, df):
        return ds.compute_statistical_digest(df)

    @staticmethod
    def _humanize_col(name):
        return ds.humanize_col(name)

    def _humanize_df_columns(self, df):
        return ds.humanize_df_columns(df)

    @staticmethod
    def _is_placeholder_col(name):
        return ds.is_placeholder_col(name)

    async def _call_llm(self, prompt, system_role=None, enable_thinking=False,
                        max_tokens=2500):
        return await llm.call_llm(
            prompt, system_role, enable_thinking=enable_thinking,
            max_tokens=max_tokens, model_override=self.model_override,
        )

    async def _call_llm_stream(self, prompt, system_role=None, max_tokens=2500):
        async for chunk in llm.call_llm_stream(
            prompt, system_role, max_tokens=max_tokens,
            model_override=self.model_override,
        ):
            yield chunk

    async def _get_food_kb_context_with_timeout(self, df, timeout_secs=3.0):
        return await sc.get_food_kb_context_with_timeout(df, timeout_secs)

    @staticmethod
    def _has_time_column(df):
        from .statistical import _has_time_column
        return _has_time_column(df)
