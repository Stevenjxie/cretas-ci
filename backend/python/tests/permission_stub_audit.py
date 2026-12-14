"""找出「不看参数、谁问都给同一个答案」的 Java 权限判定测试桩 (FABLE-AI-RECURRING-1214 第 3 项)。

背景 (B715, 2026-12-14): 上传分析的金额遮盖测试全绿、线上照漏。路由问 Java 的是 spec=SALES_OR_FINANCE,
应该问 UPLOAD; 测试里的 Java 桩两个 spec 给同一个答案, 所以问错了也是绿的。

Python 问 Java 要权限结论的出口:

  /api/internal/permissions/insight-price-view   判别参数 spec    smartbi/services/insight_price_visibility.py
  /api/internal/permissions/user-check           判别参数 code    client_requirement/completeness_calculator.py
  /api/mobile/{factory}/smart-bi/cost-product-access  (本闸不管) 回的是「哪些产品可见」的集合, 不是一个布尔结论;
                                                 桩天然要按产品给答案, 由 test_cost_scope_security.py 守

三种桩, 都走 AST (不跑被测代码):

  http     MockTransport 处理函数里出现上表路径 —— 必须按判别参数分支 (与单个常量比较, 或拿它当字典键)。
           只 pop 出来、或只断言「属于某个多元素集合」不算: 那正是 B715 的桩。
  spec_fn  把 ``*_for_spec(request, spec)`` 换成自己的函数 —— 函数体必须用到 spec 参数 (同上判据)。
  wrapper  把不带 spec 的包装 (can_view_insight_prices / can_view_upload_prices) 整个换掉 —— 路由选哪个 spec
           这一步被跳过, 一律算盲桩, 只许减少 (登记表 permission_stub_baseline.json)。
"""
from __future__ import annotations

import ast
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, Iterable, List, Optional

ENDPOINTS: Dict[str, str] = {
    "/permissions/insight-price-view": "spec",
    "/permissions/user-check": "code",
}
# 替身函数里判别参数排第几个 (从 0 数): (request, spec) / (factory_id, user_id, codes)
SPEC_FUNCTIONS = {"can_view_insight_prices_for_spec": 1, "insight_price_grant_for_spec": 1,
                  "_java_user_has_any_permission": 2}
WRAPPERS = {"can_view_insight_prices", "can_view_upload_prices"}


@dataclass(frozen=True)
class Finding:
    path: str
    line: int
    kind: str      # http / spec_fn / wrapper
    detail: str

    def key(self) -> str:
        return f"{self.path}::{self.kind}"


def _const_str(node) -> Optional[str]:
    return node.value if isinstance(node, ast.Constant) and isinstance(node.value, str) else None


def _is_single_value(node) -> bool:
    """一个常量, 或只有一个元素的集合/元组/列表。"""
    if isinstance(node, ast.Constant):
        return True
    if isinstance(node, (ast.Set, ast.Tuple, ast.List)):
        return len(node.elts) == 1
    return isinstance(node, (ast.Name, ast.Attribute))  # 与变量比较: 测试自己声明了期望值


def _names_bound_to_key(fn: ast.AST, key: str, seed: Iterable[str] = ()) -> set:
    """函数里承载判别参数的变量名: params['spec'] / params.get('spec') / params.pop('spec', ..) 赋给的名字, 加上形参。"""
    names = set(seed)
    for node in ast.walk(fn):
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            if _reads_key(node.value, key):
                names.add(node.targets[0].id)
    return names


def _reads_key(node, key: str) -> bool:
    for sub in ast.walk(node):
        if isinstance(sub, ast.Subscript) and _const_str(sub.slice) == key:
            return True
        if (isinstance(sub, ast.Call) and isinstance(sub.func, ast.Attribute)
                and sub.func.attr in {"get", "pop", "get_list"} and sub.args and _const_str(sub.args[0]) == key):
            return True
    return False


def _carries(node, names: set, key: Optional[str]) -> bool:
    if isinstance(node, ast.Name) and node.id in names:
        return True
    return key is not None and _reads_key(node, key)


def discriminates(fn: ast.AST, names: set, key: Optional[str]) -> bool:
    """函数的结论是否随判别参数变化 (保守判据, 宁可错报盲桩)。"""
    for node in ast.walk(fn):
        if isinstance(node, ast.Compare) and len(node.ops) == 1:
            left, right = node.left, node.comparators[0]
            if isinstance(node.ops[0], (ast.Eq, ast.NotEq, ast.Is, ast.IsNot)):
                if (_carries(left, names, key) and _is_single_value(right)) or \
                        (_carries(right, names, key) and _is_single_value(left)):
                    return True
            if isinstance(node.ops[0], (ast.In, ast.NotIn)) and _carries(right, names, key) and _is_single_value(left):
                return True  # 'procurement:read' in codes
            if isinstance(node.ops[0], (ast.In, ast.NotIn)) and _carries(left, names, key):
                if isinstance(right, (ast.Set, ast.Tuple, ast.List)):
                    if len(right.elts) == 1:
                        return True
                    # 多元素集合: 只有放在 if / 条件表达式 / 布尔返回里才算分支; 放在 assert 里只是「都接受」
                    if not _inside_assert(fn, node):
                        return True
                else:
                    return True  # in <变量>: 测试声明的集合
        # 拿判别参数当字典键 / .get(spec): 每个 spec 各有答案
        if isinstance(node, ast.Subscript) and _carries(node.slice, names, None):
            return True
        if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr == "get"
                and node.args and _carries(node.args[0], names, None)):
            return True
        if isinstance(node, ast.Match) and _carries(node.subject, names, key):
            return True
        # (factory, user, spec) == ("F006", 19, "PURCHASE"): 整组严格相等
        if isinstance(node, ast.Compare) and isinstance(node.ops[0], ast.Eq):
            for side in (node.left, node.comparators[0]):
                if isinstance(side, ast.Tuple) and any(_carries(e, names, key) for e in side.elts):
                    return True
        # 把问到的 spec 记下来 (seen.append(spec) / policy.spec = spec), 由测试正文断言问的是哪一个
        if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr in {"append", "add"}
                and any(_carries(sub, names, None) for arg in node.args for sub in ast.walk(arg))):
            return True
        if (isinstance(node, ast.Assign) and isinstance(node.targets[0], (ast.Attribute, ast.Subscript))
                and _carries(node.value, names, None)):
            return True
    # 只抛异常、从不给结论的替身 (「不该问到这里」) 不是授权桩
    if not any(isinstance(n, ast.Return) and n.value is not None for n in ast.walk(fn)) and not isinstance(fn, ast.Lambda) \
            and any(isinstance(n, ast.Raise) for n in ast.walk(fn)):
        return True
    # 整份参数与一个字面量字典相等 (断言里也算): 多一个 spec 就红, 等于按 spec 严格
    for node in ast.walk(fn):
        if isinstance(node, ast.Compare) and isinstance(node.ops[0], ast.Eq):
            sides = [node.left, node.comparators[0]]
            if any(isinstance(s, ast.Dict) for s in sides) and any(
                    isinstance(s, ast.Call) and getattr(s.func, "id", "") == "dict" for s in sides):
                return True
    return False


def _inside_assert(fn: ast.AST, target: ast.AST) -> bool:
    for node in ast.walk(fn):
        if isinstance(node, ast.Assert) and any(sub is target for sub in ast.walk(node)):
            return True
    return False


def _functions(tree: ast.AST):
    for node in ast.walk(tree):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.Lambda)):
            yield node


def _patched_name(call: ast.Call) -> Optional[tuple]:
    """monkeypatch.setattr(obj, 'name', repl) / setattr('pkg.mod.name', repl) / patch(.object)(..) -> (name, repl)。"""
    func = call.func
    attr = func.attr if isinstance(func, ast.Attribute) else getattr(func, "id", "")
    if attr not in {"setattr", "patch", "object"}:
        return None
    strings = [(i, _const_str(a)) for i, a in enumerate(call.args) if _const_str(a)]
    for index, text in strings:
        name = text.rsplit(".", 1)[-1]
        if name in set(SPEC_FUNCTIONS) | WRAPPERS:
            repl = call.args[index + 1] if len(call.args) > index + 1 else None
            for kw in call.keywords:
                if kw.arg in {"new", "side_effect", "new_callable"}:
                    repl = kw.value
            return name, repl
    return None


def audit_source(source: str, path: str) -> List[Finding]:
    tree = ast.parse(source)
    defs = [n for n in ast.walk(tree) if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef))]

    def nearest(name: str, line: int):
        # 同名替身在一个文件里常有好几个 (每个用例各定义一个 permission): 取调用处之前最近的那个
        before = [d for d in defs if d.name == name and d.lineno <= line]
        return max(before, key=lambda d: d.lineno) if before else next((d for d in defs if d.name == name), None)
    findings: List[Finding] = []

    for fn in _functions(tree):
        if isinstance(fn, ast.Lambda):
            continue
        own = [n for n in ast.walk(fn)]
        nested = {id(s) for child in own if child is not fn and isinstance(child, (ast.FunctionDef, ast.AsyncFunctionDef))
                  for s in ast.walk(child)}
        for node in own:
            text = _const_str(node)
            if text is None or id(node) in nested:
                continue
            for suffix, key in ENDPOINTS.items():
                if text.endswith(suffix) or (suffix in text and "{" not in text and text.startswith("/api/")):
                    names = _names_bound_to_key(fn, key)
                    if not discriminates(fn, names, key):
                        findings.append(Finding(path, fn.lineno, "http",
                                                f"{fn.name}: 处理 {suffix} 但结论不随 {key} 变化"))
                    break
            else:
                continue
            break

    for node in ast.walk(tree):
        if not isinstance(node, ast.Call):
            continue
        patched = _patched_name(node)
        if patched is None:
            continue
        name, repl = patched
        if name in WRAPPERS:
            findings.append(Finding(path, node.lineno, "wrapper", f"整个替换 {name} (不经过 spec 选择)"))
            continue
        target = nearest(repl.id, node.lineno) if isinstance(repl, ast.Name) else repl if isinstance(repl, ast.Lambda) else None
        if target is None:
            findings.append(Finding(path, node.lineno, "spec_fn", f"{name} 换成常量桩 (看不到 spec)"))
            continue
        args = target.args.args
        position = SPEC_FUNCTIONS[name]
        spec_arg = args[position].arg if len(args) > position else None
        if spec_arg is None and target.args.vararg is not None:
            spec_arg = target.args.vararg.arg  # (*args): 整包记下来也算
        if spec_arg is None or not discriminates(target, {spec_arg}, None):
            findings.append(Finding(path, node.lineno, "spec_fn", f"{name} 的替身不看判别参数"))
    return findings


def test_files(root: Path) -> List[Path]:
    out = []
    for path in sorted(root.rglob("*.py")):
        rel = path.relative_to(root).as_posix()
        if any(part in {"venv", ".venv", "node_modules", "__pycache__"} for part in path.parts):
            continue
        if path.name in {"permission_stub_audit.py", "test_permission_stub_param_gate.py", "java_price_policy_stub.py"}:
            continue
        if path.name.startswith("test_") or "/tests/" in "/" + rel:
            out.append(path)
    return out


def audit_tree(root: Path) -> List[Finding]:
    findings: List[Finding] = []
    for path in test_files(root):
        source = path.read_text(encoding="utf-8")
        if not any(token in source for token in (*ENDPOINTS, *SPEC_FUNCTIONS, *WRAPPERS)):
            continue
        findings.extend(audit_source(source, path.relative_to(root).as_posix()))
    return findings


def counts(findings: Iterable[Finding]) -> Dict[str, int]:
    out: Dict[str, int] = {}
    for finding in findings:
        out[finding.key()] = out.get(finding.key(), 0) + 1
    return dict(sorted(out.items()))


if __name__ == "__main__":  # python tests/permission_stub_audit.py [--write-baseline]
    import json
    import sys

    base = Path(__file__).resolve().parents[1]
    found = audit_tree(base)
    if "--write-baseline" in sys.argv:
        target = Path(__file__).with_name("permission_stub_baseline.json")
        with open(target, "w", encoding="utf-8", newline="\n") as handle:
            json.dump(counts(found), handle, ensure_ascii=False, indent=2)
            handle.write("\n")
    for item in found:
        print(f"{item.kind:8} {item.path}:{item.line} {item.detail}")
    print(f"total={len(found)}")
