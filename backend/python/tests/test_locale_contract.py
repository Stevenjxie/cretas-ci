from common.locale import resolve_locale

import pytest


@pytest.mark.parametrize(
    ("header", "personal", "factory", "expected"),
    [
        ("fr-FR, EN-US;q=0.4, ZH-cn;q=0.9", "en-US", "it-IT", "zh-CN"),
        ("fr-FR, *, en, it-IT;q=0, zh-CN;q=1.1", "en-US", "it-IT", "en-US"),
        (None, None, "it-IT", "it-IT"),
        (None, None, None, "zh-CN"),
        ("it-IT;q=0.6,en-US;q=0.6", None, None, "it-IT"),
        ("fr-FR", "invalid", "invalid", "zh-CN"),
        ("en-US;q=0, it-IT;q=0.1", "en-US", None, "it-IT"),
    ],
)
def test_resolve_locale(header, personal, factory, expected):
    assert resolve_locale(header, personal, factory) == expected
