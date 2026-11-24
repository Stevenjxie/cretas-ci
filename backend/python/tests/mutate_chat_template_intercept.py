"""Run behavioral mutations in isolated pytest imports, without editing source.

From backend/python: python -m tests.mutate_chat_template_intercept
"""
from importlib.abc import MetaPathFinder
from importlib.machinery import PathFinder, SourceFileLoader
import subprocess
import sys


CHAT = "smartbi.api.chat"
FORMATTER = "smartbi.services.materialized_analytics.query_router"
ROUTING_TEST = "tests/test_chat_template_intercept.py"
LANGUAGE_TEST = "tests/test_chat_chinese_language.py"
MUTATIONS = {
    "free-text-intercept": (
        CHAT, "matched_code = request.template_code",
        'matched_code = request.template_code or "top_n_by_dim"', f"{ROUTING_TEST} -k typed",
    ),
    "ignore-selected-id": (
        CHAT, 'row for row in results if row["code"] == matched_code',
        "row for row in results", f"{ROUTING_TEST} -k unknown",
    ),
    "missing-chart-scope": (
        FORMATTER, "title=title, template_scope=scope,", "title=title,", f"{ROUTING_TEST} -k shortcut",
    ),
    "skip-chinese-validation": (
        CHAT, "if locale == DEFAULT_AI_LOCALE and full_text.strip():", "if False:",
        "tests/test_chat_chinese_language.py -k does_not_display",
    ),
    "unbounded-writeback": (
        CHAT, "await asyncio.wait_for(persist_turn(), timeout=_CHAT_WRITEBACK_TIMEOUT_S)",
        "await persist_turn()", "tests/test_chat_writeback_timeout.py -k stall",
    ),
    "buffer-chinese-until-complete": (
        CHAT, "if self.has_chinese:", "if False:", f"{LANGUAGE_TEST} -k streams_closed",
    ),
    "drop-direct-business-names": (
        CHAT, "names=business_names(request.data or request.fields),", "names=(),",
        f"{LANGUAGE_TEST} -k exact_business_name",
    ),
    "classify-name-lines-as-foreign": (
        CHAT, "    if (not sentence.endswith",
        '    if any(valid_output(sentence, locale) for locale in ("en-US", "it-IT")):\n'
        '        return True\n'
        "    if (not sentence.endswith",
        f"{LANGUAGE_TEST} -k keeps_menu_labels",
    ),
}


def run_mutant(name):
    import pytest

    module, before, after, selector = MUTATIONS[name]

    class ModifiedLoader(SourceFileLoader):
        def get_code(self, fullname):
            source = self.get_source(fullname)
            if source.count(before) != 1:
                raise RuntimeError(f"{name}: expected exactly one matching source fragment")
            return compile(source.replace(before, after), self.path, "exec")

    class ModifiedImport(MetaPathFinder):
        def find_spec(self, fullname, path=None, target=None):
            if fullname != module:
                return None
            spec = PathFinder.find_spec(fullname, path)
            spec.loader = ModifiedLoader(fullname, spec.origin)
            return spec

    sys.meta_path.insert(0, ModifiedImport())
    return pytest.main([*selector.split(), "-q", "--tb=short", "--disable-warnings"])


def main():
    failed_as_expected = 0
    for name in MUTATIONS:
        result = subprocess.run([sys.executable, "-m", "tests.mutate_chat_template_intercept", name],
                                capture_output=True, encoding="utf-8", errors="replace", timeout=120)
        print(f"\n{name}: exit={result.returncode}", flush=True)
        print(result.stdout, end="", flush=True)
        print(result.stderr, end="", flush=True)
        if result.returncode == 1 and "FAILED tests/" in result.stdout and "ERROR" not in result.stdout:
            failed_as_expected += 1
    print(f"Expected behavioral failures: {failed_as_expected}/{len(MUTATIONS)}")
    return 0 if failed_as_expected == len(MUTATIONS) else 1


if __name__ == "__main__":
    raise SystemExit(run_mutant(sys.argv[1]) if len(sys.argv) > 1 else main())
