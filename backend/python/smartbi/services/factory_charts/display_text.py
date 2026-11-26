"""Owner-facing wording for dataset labels.

`Dataset.source` is an internal key (`production · ...`) that engine code splits
and matches on, so it must stay unchanged.  This module only derives the text
shown to the factory user.
"""
import re

_KEY = re.compile(r'[A-Za-z0-9_\-|]+')
_TIMESTAMP = re.compile(r'(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2})(?::\d{2}(?:\.\d+)?)?')
_IMPLEMENTATION_WORDS = ('单位快照',)


def source_display(source) -> str:
    parts = [p.strip() for p in str(source or '').split(' · ')]
    if parts and _KEY.fullmatch(parts[0]):
        parts = parts[1:]
    parts = [p for p in parts if p and not any(w in p for w in _IMPLEMENTATION_WORDS)]
    text = ' · '.join(parts)
    text = re.sub(r'此期间最后同步[：:]\s*', '最后同步 ', text)
    return _TIMESTAMP.sub(r'\1 \2', text)
