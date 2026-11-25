"""Round 9: a picked fact that has no value must make the whole answer a refusal, never a rendered gap."""
from types import SimpleNamespace

from smartbi.services import upload_answer_binding as binding


def _selection(*facts):
    return SimpleNamespace(facts=list(facts))


def test_an_unavailable_fact_refuses_instead_of_rendering(monkeypatch):
    bad = SimpleNamespace(value=None, unavailable="no_coverage", group=None, name="合计")
    monkeypatch.setattr(binding, "_empty_group", lambda _f: False)
    called = []
    monkeypatch.setattr(binding, "_render_selected", lambda *a, **k: called.append(1) or "BODY")
    bound = binding._render_picked([_selection(bad)], SimpleNamespace(), "zh-CN", "71", False)
    assert not called, "an unavailable fact must stop before any body is rendered"
    assert "BODY" not in bound.text and bound.reason == "no_usable_plan"


def test_a_fully_empty_group_is_the_only_valueless_fact_that_may_render(monkeypatch):
    empty = SimpleNamespace(value=None, unavailable=None, group="x", name="合计")
    monkeypatch.setattr(binding, "_empty_group", lambda _f: True)
    monkeypatch.setattr(binding, "_render_selected", lambda *a, **k: "BODY")
    monkeypatch.setattr(binding, "_cut_note", lambda *a, **k: "")
    monkeypatch.setattr(binding, "_skipped_note", lambda *a, **k: "")
    bound = binding._render_picked([_selection(empty)], SimpleNamespace(), "zh-CN", "71", False)
    assert "BODY" in bound.text
