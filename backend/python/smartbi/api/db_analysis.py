"""
Database Analysis API

Provides endpoints for analyzing data directly from PostgreSQL.
These endpoints enable Java backend to delegate analysis to Python
while data is stored in PostgreSQL.
"""

import logging
from typing import Optional

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel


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

# B150 选 A (BI-PRICE-R3-1209): /overview, /aggregate, /distinct, /fields 已删除 —— 前端与 Java 均无调用,
# 且三者对任意字段返回原始金额 / 合计, 无价格权限判定。上传表分析的金额出口只保留经价格判定的路由。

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
