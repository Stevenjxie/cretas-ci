import pytest

from tests._price_assert import assert_amount_absent


def test_amount_boundaries():
    assert_amount_absent('1999 9990 0.999 999.5 999.01 20:12:17.999897', 999)
    for text in ('999', '"999"', '999.0', '999.00', '{"message":"应收999元"}'):
        with pytest.raises(AssertionError, match="exposed amount"):
            assert_amount_absent(text, 999)


def test_amount_formats():
    for text, amount in [('98,765.00', 98765), ('-123.450', -123.45), ('999.5', 999.5)]:
        with pytest.raises(AssertionError, match="exposed amount"):
            assert_amount_absent(text, 83112, amount)
