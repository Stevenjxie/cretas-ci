"""Read the configured Blacklake catalogue for the existing analysis planner."""
import logging

from smartbi.services import external_production as snapshots
from . import blacklake_cost, blacklake_production, blacklake_yield, sources

logger = logging.getLogger(__name__)


async def is_blacklake(http_request, factory_id: str) -> bool:
    if not hasattr(http_request.state, "configured_blacklake_catalogue"):
        http_request.state.configured_blacklake_catalogue = await snapshots.has_configured_blacklake(factory_id)
    return http_request.state.configured_blacklake_catalogue


async def load(factory_id, request, can_price, http_request):
    start, end = ((request.start_date, request.end_date)
                  if request.start_date and request.end_date else sources.dates(request))
    datasets, errors = [], []
    gaps = [{
        "id": "blacklake.coverage", "title": "黑湖同步范围",
        "missing": ["当前已同步报工、工单成本及领料，未提供销售、采购、库存余额与抽检记录"],
    }]
    try:
        production = await snapshots.load_external_production(factory_id, start, end, configured_source=True)
        if production is not None and production.rows:
            datasets.append(blacklake_production.dataset_for(production, production.rows))
        else:
            gaps.append({"id": "blacklake.production", "title": "黑湖报工", "missing": ["所选期间没有黑湖报工记录"]})
    except Exception:
        logger.exception("Blacklake catalogue production read failed")
        errors.append({"source": "黑湖报工", "message": "黑湖报工读取失败，请重试"})
    if can_price:
        costs, error = await blacklake_cost.load(factory_id, start, end, http_request, configured_source=True)
        if costs is not None:
            datasets.append(costs)
        if error is not None:
            (gaps if "missing" in error else errors).append(error)
        issues, error = await blacklake_cost.load_issues(factory_id, start, end, http_request)
        if issues is not None:
            datasets.append(issues)
        if error is not None:
            (gaps if "missing" in error else errors).append(error)
    try:
        # Same payload and permission check as the fallback yield answer; Denied/None -> no candidate.
        reading = await blacklake_yield.read(http_request, factory_id, start, end, configured_source=True)
        if isinstance(reading, dict):
            yield_dataset = blacklake_yield.dataset_for(reading, blacklake_yield.collected_at(reading), end)
            if yield_dataset is not None:
                datasets.append(yield_dataset)
    except Exception:
        logger.warning("Blacklake yield catalogue source unavailable", exc_info=True)
    return datasets, errors, gaps
