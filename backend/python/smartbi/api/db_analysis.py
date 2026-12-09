"""
Database Analysis API

Provides endpoints for analyzing data directly from PostgreSQL.
These endpoints enable Java backend to delegate analysis to Python
while data is stored in PostgreSQL.
"""

import logging
from typing import Optional

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel

from common.tenant_identity import scoped_factory

from config import get_settings

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/api/smartbi/analysis/db", tags=["Database Analysis"])

settings = get_settings()


# ==================== Request/Response Models ====================

class FieldDefinition(BaseModel):
    originalName: str
    standardName: Optional[str] = None
    fieldType: Optional[str] = None
    semanticType: Optional[str] = None
    chartRole: Optional[str] = None
    isDimension: bool = False
    isMeasure: bool = False
    isTime: bool = False


# ==================== Database Dependency ====================

def get_db_session():
    """Get database session if PostgreSQL is enabled"""
    if not settings.postgres_enabled:
        raise HTTPException(
            status_code=503,
            detail="PostgreSQL is not enabled. Set POSTGRES_ENABLED=true in environment."
        )

    from database.connection import get_db_context, is_postgres_enabled

    if not is_postgres_enabled():
        raise HTTPException(
            status_code=503,
            detail="PostgreSQL connection not available"
        )

    with get_db_context() as db:
        yield db


# ==================== Endpoints ====================

# B150 选 A (BI-PRICE-R3-1209): /overview, /aggregate, /distinct 已删除 —— 前端与 Java 均无调用,
# 且三者对任意字段返回原始金额 / 合计, 无价格权限判定。上传表分析的金额出口只保留经价格判定的路由。

@router.get("/fields/{upload_id}")
async def get_field_definitions(upload_id: int, http_request: Request):
    """
    Get field definitions for an upload.

    Returns metadata about each field including type, semantic type,
    and chart role for frontend rendering.
    """
    caller = scoped_factory(http_request, http_request.query_params.get("factory_id"))
    if not settings.postgres_enabled:
        raise HTTPException(status_code=503, detail="PostgreSQL is not enabled")

    from database.connection import get_db_context, is_postgres_enabled
    from database.repository import FieldDefinitionRepository

    if not is_postgres_enabled():
        raise HTTPException(status_code=503, detail="PostgreSQL connection not available")

    try:
        with get_db_context() as db:
            # 工厂隔离: 只能看本厂上传的字段定义 (他厂与不存在一律 404, 不可探测)
            from database.models import SmartBiPgExcelUpload
            owned = db.query(SmartBiPgExcelUpload.id).filter(
                SmartBiPgExcelUpload.id == upload_id,
                SmartBiPgExcelUpload.factory_id == caller,
            ).first()
            if owned is None:
                raise HTTPException(status_code=404, detail="upload not found")
            field_repo = FieldDefinitionRepository(db)
            fields = field_repo.get_by_upload_id(upload_id)

            return {
                "success": True,
                "data": [f.to_dict() for f in fields]
            }

    except Exception as e:
        logger.error(f"Failed to get fields: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail="处理失败，请稍后重试")


@router.get("/health")
async def db_health_check():
    """Check PostgreSQL connection health"""
    if not settings.postgres_enabled:
        return {
            "status": "disabled",
            "message": "PostgreSQL is not enabled"
        }

    from database.connection import test_connection

    if test_connection():
        return {
            "status": "healthy",
            "message": "PostgreSQL connection is working"
        }
    else:
        return {
            "status": "unhealthy",
            "message": "PostgreSQL connection failed"
        }
