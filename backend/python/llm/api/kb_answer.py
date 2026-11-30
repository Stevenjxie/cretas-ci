"""Internal route: 通用问答 (大模型 + 知识库检索)。只收 Java 内部调用 (X-Internal-Secret)。"""
from __future__ import annotations

import logging

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, field_validator

from llm.kb_answer import service

logger = logging.getLogger(__name__)
router = APIRouter()


class KbQuestion(BaseModel):
    model_config = ConfigDict(extra="forbid")
    question: str = Field(min_length=1, max_length=2000)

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
    try:
        result = await service.answer_question(body.question, service.food_kb_retrieve, service.local_27b_chat)
    except Exception as exc:  # 检索器未就绪 / 本地模型忙或连不上: 502, Java 回旧路径
        logger.warning("kb_answer failed reason=%s", type(exc).__name__)
        raise HTTPException(status_code=502, detail="kb answer unavailable") from exc
    logger.info("kb_answer hit=%s grounded=%s reason=%s model=%s retrieval_ms=%s llm_ms=%s",
                result.hit, result.grounded, result.reason, result.model, result.retrieval_ms, result.llm_ms)
    return result.to_dict()
