"""LSM-REGION-GATE-1129: capability 词表要认得真实上传的区域/销售额列.

驾驶舱「区域销售分布」卡 requires ['store_name','net_amount']; 六膳门上传把区域映射到
「区域」、销售额映射到 sales_amount, 旧 smart_bi_sales_data 是 region / amount 列。
"""
from __future__ import annotations
import pytest

from smartbi.capability.calculator import CapabilityCalculator
from tests.test_capability_calculator_unit import _build_mock_pool

REGION_CARD_REQUIRES = {"store_name", "net_amount"}


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "columns",
    [
        ["date", "product_name", "qty_sold", "区域", "sales_amount"],  # 六膳门网页上传
        ["date", "region", "amount"],  # 旧 smart_bi_sales_data
        ["地区", "销售额"],
    ],
)
async def test_real_region_and_amount_columns_satisfy_region_card(columns):
    pool, _ = _build_mock_pool(rows=columns)
    result = await CapabilityCalculator(pool).get_capabilities("F_LSM")
    assert REGION_CARD_REQUIRES <= result


@pytest.mark.asyncio
async def test_factory_without_region_or_amount_stays_gated():
    pool, _ = _build_mock_pool(rows=["date", "product_name", "qty_sold"])
    result = await CapabilityCalculator(pool).get_capabilities("F_PLAIN")
    assert result == {"date", "product_name", "qty_sold"}
    assert not (REGION_CARD_REQUIRES & result)


@pytest.mark.asyncio
async def test_capability_is_per_factory_not_leaked():
    pool_a, _ = _build_mock_pool(rows=["区域", "sales_amount"])
    pool_b, _ = _build_mock_pool(rows=["date"])
    a = await CapabilityCalculator(pool_a).get_capabilities("F_A")
    b = await CapabilityCalculator(pool_b).get_capabilities("F_B")
    assert REGION_CARD_REQUIRES <= a
    assert not (REGION_CARD_REQUIRES & b)


def test_extra_aliases_do_not_leak_into_silver_canonical_value():
    from smartbi.canonical.silver_writers._helpers import canonical_value
    assert canonical_value({"区域": "华东"}, "store_name") is None
    assert canonical_value({"销售额": 100}, "net_amount") is None
