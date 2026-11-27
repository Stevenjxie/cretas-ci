"""Run the Web Admin Gate shell step and its real checker on shallow event checkouts."""

import argparse
import os
from pathlib import Path
import shlex
import shutil
import subprocess
from tempfile import TemporaryDirectory

import yaml


ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / '.github/workflows/web-admin-gate.yml'
CHECKER = 'web-admin/scripts/check-hardcoded-chinese.mjs'


def git(directory, *args):
    return subprocess.check_output(['git', '-C', directory, *args], text=True).strip()


def commit(directory, name, content):
    path = directory / 'web-admin/src' / name
    path.write_text(content, encoding='utf-8')
    git(directory, 'add', str(path))
    git(directory, 'commit', '-m', name)
    return git(directory, 'rev-parse', 'HEAD')


def render(expression, event):
    for path in expression.removeprefix('${{ ').removesuffix(' }}').split(' || '):
        value = {'github': {'event': event}}
        for part in path.split('.'):
            value = value.get(part, {})
        if value:
            return value
    return ''


def main(workflow):
    steps = yaml.safe_load(workflow.read_text(encoding='utf-8'))['jobs']['vitest']['steps']
    step = next(step for step in steps if step.get('name') == 'Check new hardcoded Chinese UI copy')
    checker_path = shlex.quote((ROOT / CHECKER).as_posix())
    command = step['run'].replace(f'node {CHECKER} ', f'node {checker_path} ')

    with TemporaryDirectory(prefix='web-admin-i18n-base-') as temp:
        seed = Path(temp) / 'seed'
        (seed / 'web-admin/src').mkdir(parents=True)
        git(seed, 'init', '-b', 'main')
        git(seed, 'config', 'user.name', 'Test')
        git(seed, 'config', 'user.email', 'test@example.invalid')
        for path in ('web-admin/src/locales/locales.json', 'backend/python/common/ai_output_glossary.json'):
            (seed / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / path, seed / path)
            git(seed, 'add', path)
        clean = '<template><p>English</p></template>\n'
        violation = '<template><p>新增硬编码</p></template>\n'
        before = commit(seed, 'Before.vue', clean)
        git(seed, 'branch', 'pr-head')
        previous = commit(seed, 'Existing.vue', violation)
        git(seed, 'branch', 'fallback-tip')
        commit(seed, 'Tip.vue', clean)
        git(seed, 'checkout', 'pr-head')
        pr_head = commit(seed, 'Feature.vue', clean)
        git(seed, 'checkout', 'main')
        git(seed, 'merge', '--no-ff', 'pr-head', '-m', 'Synthetic PR merge')

        cases = [
            ('push-before-tip', 'push', 'main', {'before': before}, 1, 'Existing.vue'),
            ('push-exact-before', 'push', 'main', {'before': previous}, 0, 'Checked 2 source files'),
            ('push-missing-before', 'push', 'fallback-tip', {}, 1, 'Existing.vue'),
            ('push-zero-before', 'push', 'main', {'before': '0' * 40}, 0, 'Checked 1 source files'),
            ('pr-synthetic-base', 'pull_request', 'main', {'pull_request': {
                'head': {'sha': pr_head}, 'base': {'sha': before},
            }}, 0, 'Checked 1 source files'),
            ('merge-group-base', 'merge_group', 'main', {'merge_group': {'base_sha': previous}},
             0, 'Checked 2 source files'),
        ]
        failures = []
        for label, event_name, branch, payload, expected_code, marker in cases:
            checkout = Path(temp) / label
            git(seed, 'clone', '--depth=1', '--branch', branch, seed.as_uri(), str(checkout))
            env = os.environ | {'GITHUB_EVENT_NAME': event_name} | {
                name: render(expression, payload) for name, expression in step['env'].items()
            }
            result = subprocess.run([shutil.which('bash'), '-eo', 'pipefail', '-c', command], cwd=checkout,
                                    env=env, text=True, encoding='utf-8', errors='replace', capture_output=True)
            if (result.returncode != expected_code or marker not in result.stdout + result.stderr
                    or 'i18n: checked' not in result.stdout):
                failures.append(f'{label}: {result.returncode=}\n{result.stdout}{result.stderr}')
            else:
                print(f'{label}: checker exit {result.returncode}; {marker}')
        assert not failures, '\n'.join(failures)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--workflow', type=Path, default=WORKFLOW)
    main(parser.parse_args().workflow)
