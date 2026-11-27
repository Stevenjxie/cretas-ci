"""Load the active intent catalog for offline evaluation."""
import json
import pathlib
import re


def snake(k):
    return re.sub(r'(?<!^)(?=[A-Z])', '_', k).lower()


def load_catalog(path):
    raw = json.loads(pathlib.Path(path).read_text('utf-8'))
    return [{snake(k): v for k, v in r.items()} for r in raw if r.get('isActive') and not r.get('deletedAt')]
