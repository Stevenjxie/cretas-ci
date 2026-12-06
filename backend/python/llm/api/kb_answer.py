"""Internal route: 通用问答 (大模型 + 知识库检索)。只收 Java 内部调用 (X-Internal-Secret)。"""
from __future__ import annotations

import asyncio
import logging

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

    try:
        async with asyncio.timeout(service.TOTAL_TIMEOUT_S):
            result = await service.answer_question(body.question, service.food_kb_retrieve, chat)
    except shadow_gate.ShadowSkipped as exc:
        raise HTTPException(status_code=409, detail="shadow skipped",
                            headers={"X-Kb-Outcome": "skipped_busy"}) from exc
    except shadow_gate.ShadowPreempted as exc:
        raise HTTPException(status_code=409, detail="shadow preempted",
                            headers={"X-Kb-Outcome": "preempted"}) from exc
    except Exception as exc:  # 检索器未就绪 / 模型失败或超时: 502, Java 返回无法确认
        logger.warning("kb_answer failed reason=%s", type(exc).__name__)
        raise HTTPException(status_code=502, detail="kb answer unavailable") from exc
    logger.info("kb_answer hit=%s grounded=%s reason=%s model=%s retrieval_ms=%s llm_ms=%s",
                result.hit, result.grounded, result.reason, result.model, result.retrieval_ms, result.llm_ms)
    return result.to_dict()
