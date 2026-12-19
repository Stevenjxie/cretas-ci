"""Find the analysis generator reached from the public streaming route."""
import ast
from pathlib import Path


def analysis_stream_body():
    src = (Path(__file__).resolve().parents[1] / "smartbi" / "api" / "chat.py").read_text(encoding="utf-8")
    tree = ast.parse(src)
    route = next(n for n in tree.body if isinstance(n, ast.AsyncFunctionDef) and n.name == "general_analysis_stream")
    wrapper = next(n for n in tree.body if isinstance(n, ast.AsyncFunctionDef)
                   and n.name == "_analysis_events_with_cleanup")
    assert any(isinstance(n, ast.AsyncFor) and ast.unparse(n.iter) == "source"
               and any(isinstance(item, ast.Yield) for item in ast.walk(n))
               for n in ast.walk(wrapper))
    assert any(isinstance(n, ast.Assign) and ast.unparse(n) == "source = source_factory(leases)"
               for n in ast.walk(wrapper))
    assert any(isinstance(n, ast.Return) and isinstance(n.value, ast.Call)
               and ast.unparse(n.value.func) == "_analysis_stream_response"
               and ast.unparse(n.value.args[1]) == "_analysis_events_with_cleanup(analysis_events)"
               for n in route.body)
    return next(n for n in route.body if isinstance(n, ast.AsyncFunctionDef) and n.name == "analysis_events")
