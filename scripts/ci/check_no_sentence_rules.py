"""Compare registered sentence rules with the target Git tree (0 pass, 1 block, 2 error)."""

import argparse
import ast
from collections import Counter
from functools import lru_cache
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]
REGISTRY = 'scripts/ci/no_sentence_rules_registry.json'
BASELINE = 'scripts/ci/no_sentence_rules_baseline.json'
SOURCE_ROOTS = ('backend/java/', 'backend/python/', 'web-admin/src/', 'frontend/CretasFoodTrace/src/')
EXTRACTORS = {
    '.py': {'python_regex', 'python_phrases', 'python_question'},
    '.java': {'java_map', 'java_regex', 'java_question'},
    '.ts': {'web_regex', 'web_question'}, '.vue': {'web_regex', 'web_question'},
}
QUESTION_NAMES = {'input', 'text', 'question', 'query', 'q', 'asked'}
SCRIPT = re.compile(rb'<script(?:\s[^>]*)?>(.*?)</script\s*>', re.S | re.I)
ADVISORY = re.compile(rb'\b(?:Pattern\.compile|re\.(?:compile|search|fullmatch)|(?:query|question|userInput)\s*\.\s*(?:contains|includes|matches)|(?:PHRASE|INTENT|ROUTE|KEYWORDS)_\w+)\b')


def record(entries, value, line):
    key = json.dumps(value, ensure_ascii=False, separators=(',', ':'))
    entries.setdefault(key, []).append(line)


def python_entries(path, source, specs):
    tree = ast.parse(source, filename=path)
    values = {}
    functions = {}
    for node in tree.body:
        if isinstance(node, ast.Assign):
            for target in node.targets:
                if isinstance(target, ast.Name):
                    # Tables may be compiled in a second assignment.
                    if not isinstance(node.value, (ast.DictComp, ast.ListComp)) and not (
                        isinstance(node.value, ast.Call) and any(isinstance(arg, ast.GeneratorExp) for arg in node.value.args)
                    ):
                        values[target.id] = node.value
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name) and node.value:
            values[node.target.id] = node.value
        elif isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            functions[node.name] = node

    def static(node, seen=frozenset()):
        if isinstance(node, ast.Constant) and isinstance(node.value, str):
            return node.value
        if isinstance(node, ast.Name) and node.id in values and node.id not in seen:
            return static(values[node.id], seen | {node.id})
        if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
            left, right = static(node.left, seen), static(node.right, seen)
            if left is not None and right is not None:
                return left + right
        if isinstance(node, ast.JoinedStr):
            pieces = []
            for part in node.values:
                if isinstance(part, ast.Constant):
                    pieces.append(part.value)
                else:
                    value = static(part.value, seen)
                    pieces.append(value if value is not None else '${' + ast.unparse(part.value) + '}')
            return ''.join(pieces)
        return None

    def table(node, regex, label=()):
        if isinstance(node, ast.Dict):
            for key, value in zip(node.keys, node.values):
                if key is not None and (name := static(key)) is not None:
                    yield from table(value, regex, (*label, name))
        elif isinstance(node, (ast.List, ast.Tuple, ast.Set)):
            for child in node.elts:
                yield from table(child, regex, label)
        elif isinstance(node, ast.Call) and regex and ast.unparse(node.func) == 're.compile' and node.args:
            value = static(node.args[0])
            if value is not None:
                flags = [ast.unparse(part) for part in [*node.args[1:], *node.keywords]]
                yield [label, value, flags], node.lineno
        elif isinstance(node, ast.Call) and regex and ast.unparse(node.func) == '_patterns':
            for child in node.keywords:
                if child.arg:
                    yield from table(child.value, regex, (*label, child.arg))
        elif (value := static(node)) is not None:
            yield [label, value], node.lineno

    result = {name: {} for name in specs}
    for name, extractor in specs.items():
        entries = result[name]
        if extractor != 'python_question':
            if name in values:
                for value, line in table(values[name], extractor == 'python_regex'):
                    record(entries, value, line)
        elif name in functions:
            for call in ast.walk(functions[name]):
                if (isinstance(call, ast.Call) and len(call.args) >= 2
                        and ast.unparse(call.func) in {'re.search', 're.match', 're.fullmatch'}
                        and isinstance(call.args[1], ast.Name) and call.args[1].id in QUESTION_NAMES
                        and (pattern := static(call.args[0])) is not None):
                    record(entries, [ast.unparse(call.func), pattern,
                                      [ast.unparse(arg) for arg in [*call.args[2:], *call.keywords]]], call.lineno)
    return result


def named(node):
    return [child for child in node.named_children if 'comment' not in child.type] if node is not None else []


def walk(node):
    yield node
    for child in named(node):
        yield from walk(child)


def text(node):
    return node.text.decode('utf-8') if node is not None else ''


def binds_web_name(node, name):
    if node is None:
        return False
    if node.type in {'identifier', 'shorthand_property_identifier_pattern'}:
        return text(node) == name
    if node.type in {'object_pattern', 'array_pattern'}:
        return any(binds_web_name(child, name) for child in named(node))
    field = {
        'required_parameter': 'pattern',
        'optional_parameter': 'pattern',
        'assignment_pattern': 'left',
        'object_assignment_pattern': 'left',
        'pair_pattern': 'value',
    }.get(node.type)
    return field is not None and binds_web_name(node.child_by_field_name(field), name)


@lru_cache(maxsize=None)
def parser(java):
    from tree_sitter import Language, Parser
    if java:
        import tree_sitter_java
        return Parser(Language(tree_sitter_java.language()))
    import tree_sitter_typescript
    return Parser(Language(tree_sitter_typescript.language_typescript()))


def c_entries(path, source, specs):
    java = path.endswith('.java')
    code = source.encode('utf-8')
    if path.endswith('.vue'):
        blocks = list(SCRIPT.finditer(code))
        if not blocks:
            raise ValueError(f'{path}: Vue script not found')
        chunks, end = [], 0
        for block in blocks:
            chunks.extend((b'\n' * code[end:block.start(1)].count(b'\n'), block[1]))
            end = block.end(1)
        code = b''.join(chunks)
    tree = parser(java).parse(code)
    if tree.root_node.has_error:
        bad = next((node for node in walk(tree.root_node) if node.is_error or node.is_missing), tree.root_node)
        raise ValueError(f'{path}:{bad.start_point.row + 1}: source parse failed')
    declaration_type = 'method_declaration' if java else 'function_declaration'
    declarations, functions, locals_by_function = {}, {}, {}
    for node in walk(tree.root_node):
        if node.type == 'variable_declarator':
            name = text(node.child_by_field_name('name'))
            parent = node.parent
            while parent is not None and parent.type != declaration_type:
                parent = parent.parent
            scope = declarations if parent is None else locals_by_function.setdefault(parent.id, {})
            scope[name] = node.child_by_field_name('value')
        elif node.type == declaration_type:
            functions[text(node.child_by_field_name('name'))] = node

    def static(node, scope, seen=frozenset()):
        if node is None:
            return []
        raw = text(node)
        if node.type in {'string_literal', 'string'}:
            try:
                value = json.loads(raw) if raw.startswith('"') else ast.literal_eval(raw)
            except (ValueError, SyntaxError):
                value = raw[1:-1]
            return [value]
        if node.type == 'regex':
            return [raw]
        if node.type == 'identifier' and raw not in seen:
            return static(scope.get(raw), scope, seen | {raw})
        if node.type in {'array', 'spread_element', 'parenthesized_expression'}:
            return [value for child in named(node) for value in static(child, scope, seen)]
        if node.type == 'binary_expression' and text(node.child_by_field_name('operator')) == '+':
            left = static(node.child_by_field_name('left'), scope, seen)
            right = static(node.child_by_field_name('right'), scope, seen)
            if len(left) == len(right) == 1:
                return [left[0] + right[0]]
        if node.type in {'method_invocation', 'call_expression', 'new_expression'}:
            callee = node.child_by_field_name('function') or node.child_by_field_name('constructor')
            if java:
                owner = text(node.child_by_field_name('object'))
                method = text(node.child_by_field_name('name'))
                if owner in {'Pattern', 'java.util.regex.Pattern'} and method == 'compile':
                    args = named(node.child_by_field_name('arguments'))
                    flags = [''.join(text(part).split()) for part in args[1:]]
                    return [[value, flags] for value in static(args[0], scope, seen)] if args else []
            elif text(callee) in {'Set', 'Array.from', 'RegExp'}:
                args = named(node.child_by_field_name('arguments'))
                if args and text(callee) == 'RegExp':
                    flags = static(args[1], scope, seen) if len(args) > 1 else []
                    return [[value, flags] for value in static(args[0], scope, seen)]
                return static(args[0], scope, seen) if args else []
        return []

    def callback_words(node, operand, scope):
        """Resolve the collection in collection.some(word => question.includes(word))."""
        if operand is None or operand.type != 'identifier':
            return []
        callback = node.parent
        while callback is not None and callback.type not in {'arrow_function', 'function_expression'}:
            if callback.type == declaration_type:
                return []
            callback = callback.parent
        if callback is None:
            return []
        parameters = named(callback.child_by_field_name('parameters'))
        item = parameters[0] if parameters else callback.child_by_field_name('parameter')
        if not binds_web_name(item, text(operand)):
            return []
        argument = callback
        while argument.parent is not None and argument.parent.type == 'parenthesized_expression':
            argument = argument.parent
        args = argument.parent
        if args is None or args.type != 'arguments' or named(args)[0] != argument:
            return []
        member = args.parent.child_by_field_name('function')
        if member is not None and text(member.child_by_field_name('property')) == 'some':
            return static(member.child_by_field_name('object'), scope)
        return []

    result = {name: {} for name in specs}
    for name, extractor in specs.items():
        entries = result[name]
        if extractor in {'java_regex', 'web_regex'}:
            node = declarations.get(name)
            for value in static(node, declarations):
                record(entries, value, node.start_point.row + 1)
            continue
        function = functions.get(name)
        if function is None:
            continue
        scope = declarations | locals_by_function.get(function.id, {})
        for node in walk(function):
            if node.type != ('method_invocation' if java else 'call_expression'):
                continue
            member = node if java else node.child_by_field_name('function')
            if member is None:
                continue
            method = text(member.child_by_field_name('name' if java else 'property'))
            target = text(member.child_by_field_name('object'))
            args = named(node.child_by_field_name('arguments'))
            line = node.start_point.row + 1
            if extractor == 'java_map' and target == 'phraseToIntentMapping' and method == 'put' and len(args) == 2:
                phrase, intent = (static(arg, scope) for arg in args)
                if len(phrase) == len(intent) == 1:
                    record(entries, [phrase[0], intent[0]], line)
            elif extractor != 'java_map' and args:
                if target in QUESTION_NAMES and method in {'matches', 'match', 'search', 'includes', 'contains', 'startsWith', 'endsWith'}:
                    values = static(args[0], scope)
                    if not java and not values:
                        values = callback_words(node, args[0], scope)
                    for value in values:
                        record(entries, [method, value], line)
                elif not java and method == 'test' and text(args[0]) in QUESTION_NAMES:
                    matcher = member.child_by_field_name('object')
                    for value in static(matcher, scope) or callback_words(node, matcher, scope):
                        record(entries, [method, value], line)
    return result


@lru_cache(maxsize=128)
def parse_entries(path, source, items):
    specs = dict(items)
    if source is None:
        return {name: {} for name in specs}
    extractor = python_entries if path.endswith('.py') else c_entries
    return extractor(path, source.decode('utf-8-sig'), specs)


def git(root, *args):
    result = subprocess.run(['git', '-C', str(root), *args], capture_output=True, check=True)
    return result.stdout


def tree_reader(root, ref, paths):
    output = git(root, 'ls-tree', '-r', '-z', ref, '--', *paths)
    blobs = {}
    for entry in output.split(b'\0'):
        if entry:
            meta, path = entry.split(b'\t', 1)
            blobs[path.decode()] = meta.split()[-1].decode()
    return lambda path: read_blob(root, blobs[path]) if path in blobs else None


@lru_cache(maxsize=128)
def read_blob(root, oid):
    return git(root, 'cat-file', 'blob', oid)


def working_reader(root, path):
    try:
        return (root / path).read_bytes()
    except FileNotFoundError:
        return None


def policy(reader):
    registry_raw, baseline_raw = reader(REGISTRY), reader(BASELINE)
    if registry_raw is None and baseline_raw is None:
        return None
    if registry_raw is None or baseline_raw is None:
        raise ValueError('registry and baseline must both exist')
    registry, baseline = json.loads(registry_raw), json.loads(baseline_raw)
    if set(registry) != {'files'} or set(baseline) != {'counts'}:
        raise ValueError('unknown policy keys (including exception/allowlist)')
    files, counts = registry['files'], baseline['counts']
    if not files or files.keys() != counts.keys():
        raise ValueError('registry and baseline file sets differ or are empty')
    for path, specs in files.items():
        posix = PurePosixPath(path)
        types = EXTRACTORS.get(posix.suffix, set())
        if (not path.startswith(SOURCE_ROOTS) or str(posix) != path or '..' in posix.parts or '\\' in path
                or not specs or specs.keys() != counts[path].keys() or not set(specs.values()) <= types
                or any(not name.isidentifier() for name in specs)
                or any(type(count) is not int or count < 0 for count in counts[path].values())):
            raise ValueError(f'invalid registry/baseline entries: {path}')
    return files, counts


def compare_sources(files, before, after, counts=None, previous=None):
    blocked = []
    for path, specs in files.items():
        items = tuple(sorted(specs.items()))
        old = parse_entries(path, before(path), items)
        new = parse_entries(path, after(path), items)
        for symbol in specs:
            prior = Counter({entry: len(lines) for entry, lines in old[symbol].items()})
            current = Counter({entry: len(lines) for entry, lines in new[symbol].items()})
            limit = prior.total()
            if previous and symbol in previous.get(path, {}):
                limit = previous[path][symbol]
            if counts is not None:
                cap = counts[path][symbol]
                if cap > limit:
                    blocked.append(f'{path}:{symbol}: ceiling raised {limit} -> {cap}')
                if current.total() > cap:
                    blocked.append(f'{path}:{symbol}: {current.total()} entries exceed ceiling {cap}')
            for entry, amount in (current - prior).items():
                lines = ','.join(str(line) for line in new[symbol][entry][-amount:])
                blocked.append(f'{path}:{lines} {symbol}: added {entry}')
    return blocked


def advisories(root, base, ref):
    arguments = ['diff', '--no-ext-diff', '--no-textconv', '--unified=0', base]
    if ref:
        arguments.append(ref)
    patch = git(root, *arguments, '--', *SOURCE_ROOTS)
    path, rows = b'', 0
    for line in patch.splitlines():
        if line.startswith(b'+++ b/'):
            path = line[6:]
        elif line.startswith(b'@@'):
            rows = 0
        elif line.startswith(b'+') and ADVISORY.search(line) and not rows:
            if PurePosixPath(path.decode('utf-8', errors='replace')).suffix in {'.java', '.py', '.js', '.ts', '.tsx', '.vue'}:
                print(f'advisory: {path.decode("utf-8", errors="replace")}: review added sentence-matching shape')
                rows = 1


def check(root, base, ref=None):
    try:
        after = tree_reader(root, ref, (REGISTRY, BASELINE)) if ref else lambda path: working_reader(root, path)
        current = policy(after)
    except (ValueError, TypeError, AttributeError, KeyError) as exc:
        print(f'BLOCK policy: {exc}')
        return 1
    if current is None:
        print('BLOCK policy: registry and baseline were removed')
        return 1
    files, counts = current
    if ref:
        after = tree_reader(root, ref, files)
    before = tree_reader(root, base, (REGISTRY, BASELINE, *files))
    previous = policy(before)
    if previous:
        for path, symbols in previous[0].items():
            for symbol, extractor in symbols.items():
                if files.get(path, {}).get(symbol) != extractor:
                    print(f'BLOCK policy: removed or changed {path}:{symbol}')
                    return 1
    blocked = compare_sources(files, before, after, counts, previous[1] if previous else None)
    for item in blocked:
        print(f'BLOCK {item}')
    try:
        advisories(root, base, ref)
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        print(f'advisory: optional diff scan unavailable ({exc})')
    print(f'sentence rules: {"FAIL" if blocked else "PASS"}; {len(files)} files; '
          f'{sum(map(len, files.values()))} registered symbols; {len(blocked)} violations')
    return int(bool(blocked))


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--root', type=Path, default=ROOT)
    cli.add_argument('--base-ref', required=True)
    cli.add_argument('--ref', help='candidate tree; defaults to the working tree')
    args = cli.parse_args()
    try:
        return check(args.root.resolve(), args.base_ref, args.ref)
    except (ImportError, OSError, SyntaxError, ValueError, KeyError, TypeError, AttributeError,
            subprocess.CalledProcessError) as exc:
        print(f'sentence rules: ERROR: {exc}', file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
