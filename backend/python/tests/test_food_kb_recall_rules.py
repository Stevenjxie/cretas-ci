"""Check the recall text carried by the food KB ingestion scripts, offline."""

import importlib
import re
from pathlib import Path

import pytest


KB_DIR = Path(__file__).resolve().parents[3] / "scripts" / "food-kb"
EXPANSION_LOADERS = (
    "expand_knowledge_base",
    "expand_phase2",
    "expand_phase3",
    "expand_phase4_retail_meat",
    "expand_phase5",
    "expand_phase6",
    "expand_phase7",
    "expand_phase8",
)
GRADED_DOCUMENTS = (
    "食品召回管理办法 - 三级召回制度",
    "食品召回分级与执行流程",
    "食品安全法 - 食品召回制度",
    "食品召回制度与典型案例",
    "过敏原事故管理与召回",
    "冷鲜肉成品出厂检验与发货SOP",
)
LEGACY_MARKER = "施行至 2026-11-30"
LEGACY_RECALL = re.compile(
    r"第\s*12\s*号令|总局令\s*第\s*12\s*号|2015年9月1日起施行|"
    r"食品召回管理办法[》）)]?\s*(?:第26条|第二十六条)|"
    r"24\s*[/／、]\s*48\s*[/／、]\s*72|"
    r"(?:10|20|30)\s*(?:个)?工作日内完成(?:召回)?|"
    r"(?:召回|启动|报告)[^。；\n]{0,28}72\s*小时|"
    r"72\s*小时[^。；\n]{0,28}(?:召回|启动|报告)|"
    r"(?:二级|Class II级|II级)召回[^。]{0,100}48\s*小时|"
    r"三级召回[^。]{0,45}标签[^。\n]{0,25}(?:虚假标注|不会造成健康损害)|"
    r"标签[^。\n]{0,25}虚假标注[^。\n]{0,35}三级召回|"
    r"已经(?:或者|或)可能导致(?:严重|一般)健康损害|"
    r"自(?:召回)?公告发布之日起[^。\n]{0,40}(?:完成|工作日)|"
    r"召回信息[^。\n]{0,20}24\s*小时[^。\n]{0,12}(?:发布)?公告",
)


@pytest.fixture
def documents(monkeypatch):
    monkeypatch.syspath_prepend(str(KB_DIR))
    seed = importlib.import_module("seed_test_data")
    return [
        *seed.SEED_DOCUMENTS,
        *(
            document
            for loader in EXPANSION_LOADERS
            for category in importlib.import_module(loader).ALL_CATEGORIES.values()
            for document in category
        ),
    ]


@pytest.mark.parametrize("title", GRADED_DOCUMENTS)
def test_recall_rules_in_ingestion_documents(documents, title):
    matches = [doc for doc in documents if doc["title"] == title]
    assert len(matches) == 1, title
    content = matches[0]["content"]
    assert "第122号，2026-12-01起施行" in content
    assert "2015年第12号令（施行至 2026-11-30）" in content
    assert "第四十二条" in content

    _, grading_heading, grading = content.partition("【第九条：")
    assert grading_heading, title
    grading = grading.split("\n\n", 1)[0]
    assert "需要控制食品安全风险" in grading
    assert "一级召回：食品可能导致急性中毒、亚急性中毒、严重健康损害或死亡。" in grading
    assert "二级召回：食品可能导致慢性中毒或一般健康损害。" in grading
    assert "三级召回：食品存在其他不符合食品安全标准的情形。" in grading

    _, startup_heading, startup = content.partition("【第十一条：")
    assert startup_heading, title
    startup = startup.split("\n", 1)[0]
    assert "自发现食品安全风险起" in startup
    assert "完成第十条规定的各项启动工作" in startup
    assert re.findall(r"([一二三])级(\d+)小时", startup) == [
        ("一", "24"), ("二", "36"), ("三", "48"),
    ]

    _, completion_heading, completion = content.partition("【第十五条：")
    assert completion_heading, title
    completion = completion.split("\n", 1)[0]
    assert "自报送召回计划之日起" in completion
    assert re.findall(r"([一二三])级(\d+)日内", completion) == [
        ("一", "10"), ("二", "20"), ("三", "30"),
    ]


def test_no_undated_legacy_recall_rules_in_ingestion_documents(documents):
    assert documents
    for doc in documents:
        fields = [doc["title"], doc.get("source") or "", doc["content"]]
        tags = (doc.get("metadata") or {}).get("tags", [])
        if "召回" in doc["title"] or "召回" in "".join(tags):
            assert "72小时" not in tags, doc["title"]
        for field in fields:
            for paragraph in field.split("\n\n"):
                if "召回" not in doc["title"] and "召回" not in paragraph:
                    continue
                # An unrelated date elsewhere in a document does not date an old rule.
                match = LEGACY_RECALL.search(paragraph)
                assert not match or LEGACY_MARKER in paragraph, (doc["title"], paragraph)


@pytest.mark.parametrize("title", GRADED_DOCUMENTS)
def test_recall_versions_keep_their_own_deadlines(documents, title):
    content = next(doc["content"] for doc in documents if doc["title"] == title)
    old = content.split("【旧版第12号令", 1)[1].split("\n\n", 1)[0]
    new = content.split("【第十一条：", 1)[1].split("\n\n", 1)[0]
    assert "2026-12-01起废止" in old
    assert "一级24小时、二级48小时、三级72小时" in old
    assert "自公告发布之日起" in old
    assert "一级10个工作日、二级20个工作日、三级30个工作日" in old
    assert "二级36小时" not in old and "报送召回计划之日起" not in old
    assert "一级24小时、二级36小时、三级48小时" in new
    assert "自报送召回计划之日起" in new
    assert "一级10日内、二级20日内、三级30日内" in new


@pytest.mark.parametrize("title", ["食品安全法 - 食品召回制度", "食品召回管理办法 - 三级召回制度"])
def test_recall_first_chunk_keeps_announcement_exception(documents, title):
    from food_kb.services.document_ingester import DocumentIngester

    doc = next(d for d in documents if d["title"] == title)
    ingester = DocumentIngester()
    chunks = ingester._chunk_document(
        title, ingester._clean_text(doc["content"]), doc["category"],
        doc["source"], doc.get("version"), doc.get("metadata"),
    )
    first = chunks[0].content
    assert "第122号" in first
    assert "向社会发布公告" in first
    assert "确认食品未销售至消费者且通过召回通知即可实施召回时，可免于发布社会公告。" in first
    assert "一级24小时、二级36小时、三级48小时" in first
    assert "三级72小时" not in first
    assert any("【旧版第12号令" in c.content and "三级72小时" in c.content for c in chunks[1:])
