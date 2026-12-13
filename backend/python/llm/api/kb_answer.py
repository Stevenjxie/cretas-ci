"""Internal route: 通用问答 (大模型 + 知识库检索)。只收 Java 内部调用 (X-Internal-Secret)。"""
from __future__ import annotations

import asyncio
import json
import logging

from common.llm_router import LocalModelBusy

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, field_validator

from llm.kb_answer import service, shadow_gate

logger = logging.getLogger(__name__)
router = APIRouter()


class KbQuestion(BaseModel):
    model_config = ConfigDict(extra="forbid")
    question: str = Field(min_length=1, max_length=2000)
    shadow: bool = False  # 影子请求: 抢不到锁就跳过, 且随时让路给真实请求

    @field_validator("question")
    @classmethod
    def nonblank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("question must not be blank")
        return value.strip()


@router.post("/kb-answer")
async def kb_answer(body: KbQuestion, request: Request):
    if getattr(request.state, "auth_method", None) != "internal":
        raise HTTPException(status_code=401, detail="Internal authentication required")
    async def chat(system: str, user: str):
        return await service.configured_chat(system, user, shadow=body.shadow)

    route = {"slot": None, "provider": None, "model": None}
    token = service.request_route.set(route)
    result = None
    reason = "unknown"
    try:
        async with asyncio.timeout(service.TOTAL_TIMEOUT_S):
            result = await service.answer_question(body.question, service.food_kb_retrieve, chat)
        reason = result.reason
    except LocalModelBusy as exc:
        reason = exc.reason
        raise
    except shadow_gate.ShadowSkipped as exc:
        reason = "shadow_skipped"
        raise HTTPException(status_code=409, detail="shadow skipped",
                            headers={"X-Kb-Outcome": "skipped_busy"}) from exc
    except shadow_gate.ShadowPreempted as exc:
        reason = "shadow_preempted"
        raise HTTPException(status_code=409, detail="shadow preempted",
                            headers={"X-Kb-Outcome": "preempted"}) from exc
    except Exception as exc:  # 检索器未就绪 / 模型失败或超时: 502, Java 返回无法确认
        reason = type(exc).__name__
        raise HTTPException(status_code=502, detail="kb answer unavailable") from exc
    finally:
        logger.info("kb_answer_result %s", json.dumps({
            "outcome": "grounded" if result and result.grounded else "no_hits" if result and result.reason == "no_hits" else "cannot_confirm",
            "reason": reason, **route,
            "citations": sum(1 for m in service._BRACKET.finditer(result.answer.split('\n依据：', 1)[0])
                             if not m.group('tail') and int(m.group(1)) in {c['n'] for c in result.citations})
                         if result and result.grounded else 0,
            "cited_document_ids": [c["id"] for c in result.citations] if result else [],
            "cited_article_numbers": result.cited_articles if result else [],
        }, ensure_ascii=False))
        service.request_route.reset(token)
    return result.to_dict()
