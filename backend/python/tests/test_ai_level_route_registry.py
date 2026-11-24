"""Normal Python Gate discovers this contract; register new sibling routes explicitly."""
import ast
from functools import lru_cache
from pathlib import Path

import pytest

from smartbi.services.ai_level_routes import INGRESS, ROUTES

ROOT = Path(__file__).resolve().parents[1]
METHODS = {"get", "post", "put", "patch", "delete", "api_route"}
SINKS = {
    "call_chain", "call_chain_stream", "get_llm_http_client", "result_key",
    "generate_llm_insights", "load_materialization_results", "save_materialization_results",
    "readable_template_rows", "analysis_result",
    "NarrativeCacheService", "LlmAnswerCache", "LLMMapper", "SemanticMapper",
    "InsightGenerator", "ComprehensiveSynthesisEngine",
}


@lru_cache
def parse(path):
    return ast.parse(path.read_text(encoding="utf-8"))


def prefix_of(call):
    return next((item.value.value for item in call.keywords
                 if item.arg == "prefix" and isinstance(item.value, ast.Constant)), "")


def mount_targets(path, name):
    tree = parse(path)
    imports = {}
    for statement in ast.walk(tree):
        if not isinstance(statement, ast.ImportFrom) or not statement.module or statement.level:
            continue
        parent = ROOT.joinpath(*statement.module.split("."))
        for alias in statement.names:
            child = (parent / alias.name).with_suffix(".py")
            local = alias.asname or alias.name
            if child.is_file():
                imports[local] = (child, None)
            elif parent.with_suffix(".py").is_file():
                imports[local] = (parent.with_suffix(".py"), alias.name)

    for include in ast.walk(tree):
        if (not isinstance(include, ast.Call) or not isinstance(include.func, ast.Attribute)
                or include.func.attr != "include_router" or not isinstance(include.func.value, ast.Name)
                or include.func.value.id != name or not include.args):
            continue
        target = include.args[0]
        if isinstance(target, ast.Name):
            module, router = imports.get(target.id, (path, target.id))
        elif isinstance(target, ast.Attribute) and isinstance(target.value, ast.Name):
            module, _ = imports.get(target.value.id, (None, None))
            router = target.attr
        else:
            continue
        if module is not None and router is not None:
            yield module, router, prefix_of(include)


def mounted_routers(path, name, inherited=""):
    router_prefix = next((prefix_of(node.value) for node in ast.walk(parse(path))
                          if isinstance(node, ast.Assign) and isinstance(node.value, ast.Call)
                          and isinstance(node.value.func, ast.Name) and node.value.func.id == "APIRouter"
                          and any(isinstance(target, ast.Name) and target.id == name for target in node.targets)), "")
    actual = inherited + router_prefix
    yield path.relative_to(ROOT).as_posix(), actual, name
    for target, child, mount in mount_targets(path, name):
        yield from mounted_routers(target, child, actual + mount)


FUNCTION = (ast.FunctionDef, ast.AsyncFunctionDef)


def route_functions(tree, router):
    return (
        (decorator.args[0].value, node)
        for node in tree.body if isinstance(node, FUNCTION)
        for decorator in node.decorator_list
        if isinstance(decorator, ast.Call) and isinstance(decorator.func, ast.Attribute)
        and isinstance(decorator.func.value, ast.Name) and decorator.func.value.id in router
        and decorator.func.attr in METHODS and decorator.args
        and isinstance(decorator.args[0], ast.Constant) and isinstance(decorator.args[0].value, str)
    )


def module_file(parts):
    parent = ROOT.joinpath(*parts)
    for path in (parent.with_suffix(".py"), parent / "__init__.py"):
        if path.is_file():
            return path
    return None


def imported_symbols(path, nodes):
    result = {}
    for statement in nodes:
        if isinstance(statement, ast.ImportFrom):
            package = path.relative_to(ROOT).parts[:-statement.level] if statement.level else ()
            parts = (*package, *(statement.module or "").split(".")) if statement.module else package
            for alias in statement.names:
                module = module_file((*parts, alias.name))
                if module:
                    result[alias.asname or alias.name] = (module, ())
                elif module := module_file(parts):
                    result[alias.asname or alias.name] = (module, (alias.name,))
        elif isinstance(statement, ast.Import):
            for alias in statement.names:
                parts = alias.name.split(".")
                module = module_file(parts if alias.asname else parts[:1])
                if module:
                    result[alias.asname or parts[0]] = (module, ())
    return result


@lru_cache
def module_symbols(path):
    tree = parse(path)
    symbols = {(node.name,): node for node in tree.body if isinstance(node, (*FUNCTION, ast.ClassDef))}
    for node in tree.body:
        if isinstance(node, ast.ClassDef):
            symbols.update({(node.name, member.name): member for member in node.body
                            if isinstance(member, FUNCTION)})
    return symbols, imported_symbols(path, tree.body)


def call_reference(expr, path, aliases):
    if isinstance(expr, ast.Name):
        return aliases.get(expr.id, (path, (expr.id,)))
    if isinstance(expr, ast.Attribute) and (base := call_reference(expr.value, path, aliases)):
        module, symbol = base
        if not symbol and module.name == "__init__.py":
            parts = module.parent.relative_to(ROOT).parts
            if child := module_file((*parts, expr.attr)):
                return child, ()
        return module, (*symbol, expr.attr)
    return None


def reachable_sinks(start_path, function):
    pending = [(start_path, (function.name,), function)]
    visited = set()
    sinks = set()
    while pending:
        path, symbol, node = pending.pop()
        if (path, symbol) in visited:
            continue
        visited.add((path, symbol))
        symbols, imports = module_symbols(path)
        if isinstance(node, ast.ClassDef):
            init = (*symbol, "__init__")
            if init in symbols:
                pending.append((path, init, symbols[init]))
            continue
        nodes = list(ast.walk(node))
        aliases = imports | imported_symbols(path, nodes)
        if len(symbol) == 2:
            aliases["self"] = (path, symbol[:-1])
        for assignment in nodes:
            if (isinstance(assignment, ast.Assign) and isinstance(assignment.value, ast.Call)
                    and (ref := call_reference(assignment.value.func, path, aliases))):
                if isinstance(module_symbols(ref[0])[0].get(ref[1]), ast.ClassDef):
                    aliases.update({target.id: ref for target in assignment.targets if isinstance(target, ast.Name)})
        pending.extend((path, (*symbol, item.name), item) for item in nodes
                       if isinstance(item, FUNCTION) and item is not node)
        for call in (item for item in nodes if isinstance(item, ast.Call)):
            named = call.func
            name = named.id if isinstance(named, ast.Name) else named.attr if isinstance(named, ast.Attribute) else None
            if name in SINKS:
                sinks.add(name)
                continue
            ref = call_reference(named, path, aliases)
            resolved_refs = set()
            while ref is not None and ref[1] and ref not in resolved_refs:
                resolved_refs.add(ref)
                target_path, target_symbol = ref
                if target_symbol[-1] in SINKS:
                    sinks.add(target_symbol[-1])
                    break
                targets, reexports = module_symbols(target_path)
                if target := targets.get(target_symbol):
                    pending.append((target_path, target_symbol, target))
                    break
                exported = reexports.get(target_symbol[0])
                if not exported:
                    break
                resolved = (exported[0], (*exported[1], *target_symbol[1:]))
                if resolved == ref or resolved == (path, symbol):
                    break
                ref = resolved
    return sinks


def assert_registered(relative, prefix, router, tree):
    entries = INGRESS.get((relative, prefix), {})
    functions = list(route_functions(tree, router))
    found = {suffix for suffix, _ in functions}
    assert entries.keys() <= found, (relative, entries.keys() - found)
    missing = {}
    for suffix, function in functions:
        if suffix not in entries and (sinks := reachable_sinks(ROOT / relative, function)):
            missing[prefix + suffix] = sorted(sinks)
    assert not missing, f"{relative} has unregistered AI routes: {missing}"


def test_model_and_cache_ingress_must_be_registered():
    routers = set(mounted_routers(ROOT / "main.py", "app"))
    mounts = {(relative, prefix) for relative, prefix, _ in routers}
    for (relative, prefix), entries in INGRESS.items():
        assert (relative, prefix) in mounts, (relative, prefix)
        for suffix, scene in entries.items():
            if scene != "pass":
                assert prefix + suffix in ROUTES

    failures = []
    for relative, prefix in sorted(mounts):
        shared_mount = {name for path, mount, name in routers if (path, mount) == (relative, prefix)}
        try:
            assert_registered(relative, prefix, shared_mount, parse(ROOT / relative))
        except AssertionError as error:
            failures.append(str(error))
    assert not failures, "\n" + "\n".join(failures)


def test_unregistered_dynamic_route_via_helper_fails_the_guard():
    relative = "smartbi/api/materialized_analytics.py"
    prefix = "/api/smartbi/analytics"
    tree = parse(ROOT / relative)
    # Simulate a mounted endpoint delegating to an existing handler. The new
    # endpoint itself has no recognizable cache or model call.
    added = ast.parse("""
@router.get("/preview-new/{upload_id}")
async def preview_new(upload_id, request):
    return await get_cached_analytics(upload_id, request)
""")
    with pytest.raises(AssertionError, match=r"preview-new/\{upload_id\}.*load_materialization_results"):
        assert_registered(relative, prefix, {"router"}, ast.Module(body=tree.body + added.body, type_ignores=[]))


def test_runtime_mounts_include_programmatically_added_routes():
    import inspect
    from fastapi.routing import APIRoute
    from main import app

    registered_paths = {prefix + suffix for (_, prefix), entries in INGRESS.items() for suffix in entries}
    missing = {}
    for route in app.routes:
        if not isinstance(route, APIRoute) or route.path in registered_paths:
            continue
        endpoint = inspect.unwrap(route.endpoint)
        source = inspect.getsourcefile(endpoint)
        if source is None or not (path := Path(source).resolve()).is_relative_to(ROOT):
            continue
        function = module_symbols(path)[0].get((endpoint.__name__,))
        if function and (sinks := reachable_sinks(path, function)):
            missing[route.path] = sorted(sinks)
    assert not missing, f"Mounted AI routes are missing registration: {missing}"
