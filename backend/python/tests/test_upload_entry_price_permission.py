"""B355-S1A: 上传表单一入口 (Java 流入口 -> Python /api/chat/general-analysis-stream) 的金额权限。

请求体与 Java ``PythonSmartBIClient.GeneralAnalysisCall`` 序列化出来的形状一致 (sheet_id + upload_explicitly_selected
+ context.history); 走真实路由和真实金额权限判定 (insight-price-view, 同 test_live_insight_price_permission 的搭法),
只替换上传库。没有金额权限的账号: 整条 SSE 里不能出现金额; 授权后同一张表金额才出现 (阳性对照)。
"""
import json
from unittest.mock import AsyncMock

from smartbi.api import chat
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401  (entry 依赖)
from tests.test_chart_insight_answer_cache import FACTORY
from tests.test_chart_insight_answer_cache import headers
from tests.test_live_insight_price_permission import _events, entry  # noqa: F401  (fixture)

AMOUNTS = ("96170", "96,170", "70185", "70,185", "75200", "75,200", "71234")


async def test_java_shaped_upload_request_hides_amounts_without_price_permission(entry, monkeypatch):  # noqa: F811
    from tests.test_general_analysis_answer_grounding import fields
    from tests.test_weimei_retest_r4 import FakeConn, _Pool

    client, policy = entry
    rows = [
        {"产品ID": "A01", "毛利金额元": 96170, "产量": 21},
        {"产品ID": "B01", "毛利金额元": 70185, "产量": 32},
    ] + [{"产品ID": f"P{i:02}", "毛利金额元": 75200 + i, "产量": 40 + i} for i in range(22)]

    class OwnedUpload(FakeConn):
        async def fetchrow(self, sql, upload, factory):
            assert "factory_id = $2" in sql
            return {"id": upload} if (upload, factory) == (77, FACTORY) else None

    monkeypatch.setattr("smartbi.config.get_pg_pool",
                        AsyncMock(return_value=_Pool(OwnedUpload({77: (rows, fields(rows))}, []))))
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    monkeypatch.setattr(chat, "_v2_writeback_bg", lambda *args, **kwargs: None)
    # 与 Java 序列化一致: 无 data, 带 sheet_id / upload_explicitly_selected, 追问历史在 context.history (只含用户自己的话)
    body = {"query": "按「产品ID」汇总「毛利金额元」", "enable_thinking": False, "allow_tenant_data_fallback": False,
            "sheet_id": "77", "upload_explicitly_selected": True,
            "context": {"history": [{"role": "user", "content": "上次提到已报金额 71234 元", "upload_id": 77}]}}
    path = "/api/chat/general-analysis-stream"
    auth = headers(role="viewer", stream=True)

    policy.sales_allowed = True
    policy.allowed = False
    hidden = await client.post(path, json=body, headers=auth)
    restricted = dict(_events(hidden))["done"]
    assert restricted["success"] and "仅分析非金额经营数据" in restricted["answer"]
    assert all(value not in hidden.text for value in AMOUNTS)

    assert policy.specs == ["UPLOAD"]
    policy.allowed = True
    visible = dict(_events(await client.post(path, json=body, headers=auth)))["done"]
    assert policy.specs == ["UPLOAD", "UPLOAD"]
    values = [row[1]["value"] for row in visible["blocks"]["items"][0]["rows"]]
    assert 96170 in values and 70185 in values          # 阳性对照: 授权后同一张表金额才出现
    assert json.dumps(visible, ensure_ascii=False).count("仅分析非金额经营数据") == 0


def test_java_history_shape_reaches_the_prompt_only_for_the_same_upload():
    # M6: Java 发的历史条目带整数 upload_id; 这个形状必须进得了提示词, 他表的 / 没标记的 / 布尔 / 字符串的不进。
    java_shape = {"history": [{"role": "user", "content": "各产品的销售额占比", "upload_id": 77}]}
    kept = chat._selected_upload_context(java_shape, 77)
    assert kept == {"history": [{"role": "user", "content": "各产品的销售额占比", "upload_id": 77}]}
    assert "各产品的销售额占比" in chat._build_analysis_ctx("那第二名呢", kept)
    for foreign in (5, None, True, "77"):   # 阴性: 同一条内容, 标记不对 -> 不进 (True 是 bool 不是 int)
        item = {"role": "user", "content": "旧表的问题"}
        if foreign is not None:
            item["upload_id"] = foreign
        picked = chat._selected_upload_context({"history": [item]}, 77)
        assert picked is None, foreign
        assert "旧表的问题" not in chat._build_analysis_ctx("那第二名呢", picked)
