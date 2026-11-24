"""Read only a complete span selected by the decision layer."""
from decimal import Decimal

from .normalization import canonical
from .resources import NUMBER_SEPARATORS


DIGITS = dict(zip("零一二三四五六七八九", "0123456789"))
DIGITS.update(zip("〇壹贰叁肆伍陆柒捌玖两", "01234567892"))
SMALL = {"十": 10, "百": 100, "千": 1000}
LARGE = {"万": 10000, "亿": 100000000, "万亿": 1000000000000}
WORD_FORMS = str.maketrans({
    "拾": "十", "佰": "百", "仟": "千", "萬": "万", "億": "亿", "兩": "两", "點": "点",
    "貳": "贰", "參": "叁", "陸": "陆", "負": "负",
})
NUMERAL_CHARS = "".join(DIGITS) + "".join(SMALL) + "万亿半拾佰仟萬億兩貳參陸"
UNIT_NAMES = ("摄氏度", "百分点", "公斤", "千克", "毫克", "毫升", "分钟", "个小时", "小时", "公吨", "台套",
              "个月", "平方米", "立方米", "千米", "公里", "千瓦时",
              "kg", "ml", "kwh", "cny", "usd", "°c", "℃",
              "件", "盒", "箱", "袋", "个", "份", "张", "台", "支", "瓶", "包", "盘", "批", "单", "条",
              "辆", "人", "位", "名", "项", "笔", "组", "类", "套", "桶", "罐", "杯", "棵", "枝", "羽", "头", "亩",
              "元", "斤", "克", "吨", "升", "米", "秒", "天", "周", "分", "度", "次")
UNIT_ALIASES = {"公斤": "kg", "千克": "kg", "摄氏度": "°c", "度": "°c"}


def unit_key(unit):
    key = canonical(unit)
    return UNIT_ALIASES.get(key, key)


def split_unit(raw):
    before_half = raw[:-1].rstrip() if raw.endswith("半") else raw
    for unit in UNIT_NAMES:
        if before_half.endswith(unit):
            return before_half[:-len(unit)].rstrip(), unit, before_half != raw
    return raw, "", False


def _decimal(raw, locale):
    grouping, decimal = NUMBER_SEPARATORS[locale]
    integer, separator, fraction = raw.partition(decimal)
    parts = integer.split(grouping)

    def digits(part):
        return bool(part) and part.isascii() and part.isdecimal()

    if not all(map(digits, parts)) or (separator and not digits(fraction)):
        return None
    if len(parts) > 1 and (len(parts[0]) > 3 or any(len(p) != 3 for p in parts[1:])):
        return None
    # One separator and three trailing digits can mean either a decimal
    # fraction or a thousands group. Require a spelling with one reading.
    if (len(parts) == 2 and not separator or len(parts) == 1 and len(fraction) == 3
            and 1 <= len(integer) <= 3 and integer != "0"):
        return None
    return Decimal("".join(parts) + (("." + fraction) if separator else ""))


def _plain(raw, locale):
    if raw == "半":
        return Decimal("0.5")
    translated = raw.translate(str.maketrans(DIGITS))
    if "点" in translated:
        integer, _, part = translated.partition("点")
        if integer.isascii() and integer.isdecimal() and part.isascii() and part.isdecimal():
            return Decimal(integer + "." + part)
        return None
    return _decimal(translated, locale)


def _amount(raw, locale):
    if not raw:
        return None
    if raw in LARGE:
        return Decimal(LARGE[raw])
    for unit, factor in reversed(tuple(LARGE.items())):
        if unit not in raw:
            continue
        left, _, right = raw.partition(unit)
        if unit in right:
            return None
        left_value = _amount(left, locale)
        lower = _amount(right, locale) if right else Decimal(0)
        if left_value is None or lower is None or lower >= factor:
            return None
        if right and _plain(right, locale) is not None and not right.startswith(("零", "〇", "0")) and lower < factor / 10:
            return None
        return left_value * factor + lower

    total, previous = Decimal(0), 10000
    digits = ""
    for char in raw:
        if char not in SMALL:
            digits += char
            continue
        multiplier = SMALL[char]
        coefficient = _plain(digits, locale) if digits else (Decimal(1) if previous == 10000 else None)
        if coefficient is None or multiplier >= previous:
            return None
        total += coefficient * multiplier
        previous, digits = multiplier, ""
    if previous == 10000:
        return _plain(digits, locale)
    if not digits:
        return total
    tail = _plain(digits, locale)
    if tail is None or tail >= previous:
        return None
    if previous > 10 and not digits.startswith(("零", "〇", "0")) and tail < previous / 10:
        return None
    return total + tail


def parse_literal(text, locale):
    raw = canonical(text).replace("−", "-").translate(WORD_FORMS)
    raw, _, extra_half = split_unit(raw)
    negative = raw.startswith(("-", "负"))
    raw = raw[1:] if raw.startswith(("-", "+", "负", "正")) else raw
    if extra_half:
        value = _amount(raw, locale)
        if value is None or value != value.to_integral_value():
            return None
        value += Decimal("0.5")
    elif "分之" in raw:
        bottom, _, top = raw.partition("分之")
        denominator, numerator = _amount(bottom, locale), _amount(top, locale)
        if denominator is None or denominator == 0 or numerator is None:
            return None
        value = numerator / denominator
    else:
        scales = {"成": 10, "折": 10, "%": 100, "‰": 1000}
        factor = scales.get(raw[-1:], 1)
        amount = raw[:-1] if factor != 1 else raw
        value = _amount(amount, locale)
        if value is None:
            return None
        value /= factor
    return -value if negative else value


def noticeable_literal(text):
    raw = canonical(text).translate(WORD_FORMS)
    amount, unit, _ = split_unit(raw)
    return (bool(unit) or any(c in "十百千万亿点.,%‰成折" for c in amount)
            or "分之" in amount or sum(c.isdecimal() or c in DIGITS for c in amount) >= 2)
