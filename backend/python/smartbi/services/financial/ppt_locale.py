"""System-authored text in financial PPT exports."""
import json
from pathlib import Path

from common.locale import LOCALES

PPT_TEXT = {
    code: json.loads(Path(__file__).with_name(f"ppt_{code}.json").read_text(encoding="utf-8"))
    for code in LOCALES
}
