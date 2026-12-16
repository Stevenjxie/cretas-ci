#!/usr/bin/env bash
# GUARDS=backend/java/*/src/test/java/**
# Surefire receives file stems from shard-tests.py. A different declared name silently loses a test.
set -euo pipefail
cd "$(dirname "$0")/../.."
exec python3 -I - <<'PY'
import re
from pathlib import Path

# Consume literals and comments before counting braces. Keep punctuation so
# Foo.class in an annotation cannot be mistaken for a declaration.
tokens = re.compile(r'''
    //[^\r\n]* | /\*.*?\*/ |
    """(?:\\.|(?!""").)*""" |
    "(?:\\.|[^"\\])*" | '(?:\\.|[^'\\])*' |
    [\w$]+ | \S
''', re.VERBOSE | re.DOTALL)


def top_level_names(source):
    depth = 0
    previous = None
    for match in tokens.finditer(source):
        token = match[0]
        if token.startswith(('//', '/*')):
            continue
        if token == '{':
            depth += 1
        elif token == '}':
            depth -= 1
        elif depth == 0 and previous in ('class', 'record', 'interface', 'enum'):
            if re.fullmatch(r'[\w$]+', token):
                yield token
        previous = token


# Regression fixture: misleading comments, annotation arguments and nested types.
fixture = '''
// class Foo {
@Example(value = "class Bar {", type = Other.class)
/* class Foo {} */ class ExampleTest {
    record Nested(int value) {}
}
'''
if list(top_level_names(fixture)) != ['ExampleTest']:
    raise SystemExit('FAIL: Java declaration fixture')

files = sorted(Path('backend/java').glob('*/src/test/java/**/*.java'))
if not files:
    raise SystemExit('FAIL: no Java test sources found')
errors = 0
for path in files:
    for name in top_level_names(path.read_text(encoding='utf-8-sig')):
        if name != path.stem:
            print(f'FAIL: {path.as_posix()} declares {name}, expected {path.stem}')
            errors += 1
print(f'Java test filenames: files={len(files)} mismatches={errors}')
raise SystemExit(int(errors != 0))
PY
