import pytest

from smartbi.services.insight_price_visibility import contains_amount, redact_amounts


@pytest.mark.parametrize("amount", [
    "5万元", "1.2万元", "3亿元", "5千元", "4 万元", "¥5万", "5万块", "2.5亿美元", "¥1,200 万元",
])
def test_scaled_currency(amount):
    assert contains_amount(amount)
    assert redact_amounts(f"支付{amount},采购5万件、3千克") == "支付（金额已隐藏）,采购5万件、3千克"


def test_scale_alone_is_not_currency():
    assert not contains_amount("5万件、3千克")


def test_labeled_amount_includes_scale_and_currency():
    assert redact_amounts("金额5万元") == "（金额已隐藏）"
