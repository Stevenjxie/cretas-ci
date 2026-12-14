"""Price visibility assertions over the complete serialized response."""
import re
from decimal import Decimal


def assert_amount_absent(response_or_text, *amounts):
    text = response_or_text if isinstance(response_or_text, str) else response_or_text.text
    for amount in amounts:
        value = Decimal(str(amount)).normalize()
        forms = {format(value, "f"), format(value, ",f")}
        literal = "|".join(re.escape(form) for form in sorted(forms))
        zeros = r"(?:\.0+)?" if value == value.to_integral_value() else "0*"
        # Exclude fractional timestamps and longer numbers, but allow sentence punctuation.
        match = re.search(rf"(?<![\d.])(?:{literal}){zeros}(?!\d|\.\d)", text)
        assert match is None, f"exposed amount {match.group()} at offset {match.start()}"
