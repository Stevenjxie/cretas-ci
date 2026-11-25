"""Round 9: small decimals keep the places the data itself carries (0.0032 is not 0.00, 0.951 is not 0.95)."""
import pytest

from tests.test_upload_r9_group_limit import ask


def rows_of(value):
    return [{"班组": "甲", "产量": value}]


@pytest.mark.parametrize("value,shown,wrong", [(0.0032, "0.0032", "0.00 "), (0.951, "0.951", "0.95 ")])
async def test_max_keeps_the_data_own_decimal_places(monkeypatch, value, shown, wrong):
    plan = {"metrics": [{"name": "最大", "func": "max", "col": "产量"}]}
    done = await ask(monkeypatch, "产量最大是多少", rows_of(value), plan)
    assert f"= {shown}" in done["answer"]
    assert f"= {wrong.strip()}" not in done["answer"].replace(f"= {shown}", "")


async def test_plain_two_place_data_stays_two_places(monkeypatch):
    plan = {"metrics": [{"name": "最大", "func": "max", "col": "产量"}]}
    done = await ask(monkeypatch, "产量最大是多少", rows_of(12.5), plan)
    assert "12.50" in done["answer"]
