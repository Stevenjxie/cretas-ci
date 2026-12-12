"""Call recording transcription endpoint used by Java's WhisperTranscribeClient."""

import os
import logging
import secrets
from typing import Optional

from fastapi import APIRouter, Header, HTTPException
from pydantic import BaseModel, Field

router = APIRouter(tags=["Whisper ASR"])

logger = logging.getLogger(__name__)

# Internal secret: Java's WhisperTranscribeClient sends cretas.python.internal-secret,
# i.e. INTERNAL_API_SECRET. CRETAS_INTERNAL_SECRET is kept only as a legacy fallback.
INTERNAL_SECRET = os.getenv("INTERNAL_API_SECRET") or os.getenv("CRETAS_INTERNAL_SECRET", "")

WHISPER_BACKEND = os.getenv("WHISPER_BACKEND", "stub").lower()


class WhisperTranscribeRequest(BaseModel):
    """转写请求 — Java WhisperTranscribeClient 发起."""
    audio_url: str = Field(..., description="OSS 音频文件 URL (公开可下载或 pre-signed)")
    factory_id: Optional[str] = Field(None, description="工厂 ID (audit trail)")
    call_record_id: Optional[int] = Field(None, description="CallRecord ID (for log 关联)")
    language: str = Field("zh", description="语言代码 (zh / en / auto)")


class WhisperTranscribeResponse(BaseModel):
    """转写响应."""
    success: bool
    data: Optional[dict] = None
    message: str = ""


def _verify_internal_secret(secret_header: Optional[str]) -> bool:
    """Verify X-Internal-Secret matches the configured secret. Fails closed (B696):
    no configured secret or no header means the call is refused."""
    if not INTERNAL_SECRET or not secret_header:
        return False
    return secrets.compare_digest(secret_header.encode("utf-8"), INTERNAL_SECRET.encode("utf-8"))


@router.post("/whisper-transcribe", response_model=WhisperTranscribeResponse)
async def transcribe_audio(
    body: WhisperTranscribeRequest,
    x_internal_secret: Optional[str] = Header(None, alias="X-Internal-Secret"),
    x_factory_id: Optional[str] = Header(None, alias="X-Factory-Id"),
):
    """Report transcription as unavailable until a provider is connected."""
    if not _verify_internal_secret(x_internal_secret):
        logger.warning("whisper-transcribe: invalid X-Internal-Secret header")
        raise HTTPException(status_code=401, detail="invalid internal secret")

    if not body.audio_url or not body.audio_url.strip():
        return WhisperTranscribeResponse(
            success=False,
            data=None,
            message="audio_url 不能为空",
        )

    factory_id = body.factory_id or x_factory_id
    logger.warning(
        "whisper-transcribe: no ASR provider wired, factory=%s callRecordId=%s lang=%s backend=%s",
        factory_id, body.call_record_id, body.language, WHISPER_BACKEND,
    )

    return WhisperTranscribeResponse(success=False, data=None, message="未转写")
