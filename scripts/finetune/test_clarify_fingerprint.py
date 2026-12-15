"""Exercise the generator and --check against an isolated source tree."""
import runpy
import shutil
import sys
from pathlib import Path

import pytest

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import distill_common as dc
import tool_access_modes as modes

TOOL = """
class ListTool {
    String getToolName() { return "list"; }
    String getDescription() { return "List orders"; }
    int execute() { return 1; }
    Map getParametersSchema() {
        properties.put("page", Map.of("type", "integer", "description", "Page number"));
        return properties;
    }
}
"""


@pytest.mark.parametrize('target,old,new,expected', [
    pytest.param('tool', 'return 1;', 'return\n 2;', 0, id='body'),
    pytest.param('tool', 'List orders', 'List open orders', 1, id='description'),
    pytest.param('tool', '"page"', '"size"', 1, id='parameter-name'),
    pytest.param('tool', '"integer"', '"string"', 1, id='parameter-type'),
    pytest.param('decision', '时间范围、条数、排序、页码', '时间范围、条数', 1, id='rule'),
    pytest.param('decision', '', '# unrelated\n', 0, id='line-shift'),
    pytest.param('tool', 'List orders', 'List   orders', 0, id='whitespace'),
])
def test_check_inputs(tmp_path, monkeypatch, target, old, new, expected):
    monkeypatch.syspath_prepend(str(dc.ROOT / 'backend/python'))
    from ai import factory_catalog

    decision = Path('backend/python/ai/matcher/decision.py')
    for rel in (decision, Path('scripts/finetune/distill_pipeline.py')):
        (tmp_path / rel).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(dc.ROOT / rel, tmp_path / rel)
    tool = tmp_path / 'ListTool.java'
    tool.write_text(TOOL, encoding='utf-8')
    monkeypatch.setattr(dc, 'ROOT', tmp_path)
    monkeypatch.setattr(modes, 'TOOL_IMPL', tmp_path)
    monkeypatch.setattr(dc, 'build_intent_table', lambda: {
        'LIST': dict(read_only=True, name='List', family='orders')})
    monkeypatch.setattr(factory_catalog, 'get_catalog', lambda: {
        'canonical': {'LIST': dict(tool_name='list')}})

    def run(*args):
        main = runpy.run_path(str(HERE / 'build_clarify_rubric.py'))['main']
        main.__globals__.update(OUT=tmp_path / 'rubric.json', CONFUSIONS=[])
        monkeypatch.setattr(sys, 'argv', ['build_clarify_rubric.py', *args])
        return main()

    assert run() == 0
    assert run('--check') == 0
    path = tool if target == 'tool' else tmp_path / decision
    before = path.read_text(encoding='utf-8')
    after = before.replace(old, new, 1)
    assert before != after
    path.write_text(after, encoding='utf-8')
    assert run('--check') == expected
