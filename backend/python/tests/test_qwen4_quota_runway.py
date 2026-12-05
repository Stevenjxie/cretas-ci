import datetime as dt
import gzip
import importlib.util
from pathlib import Path
import pytest
from tests.test_aliyun_ac_free_quota_gate import _hits

PATH = Path(__file__).resolve().parents[3] / 'scripts/ops/qwen4_quota_runway.py'
spec = importlib.util.spec_from_file_location('runway', PATH)
runway = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runway)
ACCOUNTS = ('acct_one', 'acct_two')
MODEL = 'qwen4-35b-a3b'


def records(now, accounts=ACCOUNTS, usage=ACCOUNTS, amount=100):
    stamp = now.strftime('%Y-%m-%d %H:%M:%S')
    pool = f'{stamp} ACTION_LOGPROB_POOL pairs={[(a, MODEL) for a in accounts]!r}\n'
    lines = [f'{stamp} ACTION_POOL_USAGE account={a} model={MODEL} prompt_tokens={amount} completion_tokens=1\n' for a in usage]
    return pool, lines


def invoke(tmp_path, content, extra=()):
    now = dt.datetime.now()
    log = tmp_path / 'python-prod.log'
    start = now.date() - dt.timedelta(days=1)
    if content is not None:
        log.write_text(f'{start} 00:00:00 coverage\n' + content, encoding='utf-8')
    return runway.main(['--log', str(log), '--budget-start', str(start), '--alert-dir', str(tmp_path), *extra])


def test_healthy(tmp_path, capsys):
    pool, lines = records(dt.datetime.now())
    assert invoke(tmp_path, pool + ''.join(lines)) == 0
    assert 'QWEN4_RUNWAY rc=0' in capsys.readouterr().out


def test_high_usage_alert(tmp_path):
    pool, lines = records(dt.datetime.now(), amount=900000)
    assert invoke(tmp_path, pool + ''.join(lines)) == 1
    assert 'QWEN4_RUNWAY rc=1' in (tmp_path / 'qwen4-quota-alerts.log').read_text(encoding='utf-8')


def test_unreadable_log_alert(tmp_path):
    assert invoke(tmp_path, None) == 2
    assert 'QWEN4_RUNWAY rc=2' in (tmp_path / 'qwen4-quota-alerts.log').read_text(encoding='utf-8')


def test_pool_without_usage(tmp_path):
    pool, _ = records(dt.datetime.now())
    assert invoke(tmp_path, pool) == 2


def test_rotated_gzip_is_counted(tmp_path, capsys):
    pool, lines = records(dt.datetime.now(), amount=200)
    with gzip.open(str(tmp_path / 'python-prod.log') + '.1.gz', 'wt', encoding='utf-8') as f:
        f.writelines(lines)
    assert invoke(tmp_path, pool) == 0
    assert 'used=201' in capsys.readouterr().out


def test_usage_account_not_in_pool(tmp_path):
    pool, lines = records(dt.datetime.now(), usage=ACCOUNTS + ('acct_extra',))
    assert invoke(tmp_path, pool + ''.join(lines)) == 2


def test_pool_account_without_recent_usage(tmp_path):
    pool, lines = records(dt.datetime.now(), usage=ACCOUNTS[:1])
    assert invoke(tmp_path, pool + ''.join(lines)) == 2


def test_malformed_pool(tmp_path):
    now = dt.datetime.now()
    _, lines = records(now)
    assert invoke(tmp_path, f'{now:%Y-%m-%d %H:%M:%S} ACTION_LOGPROB_POOL pairs=[broken]\n' + ''.join(lines)) == 2


def test_usage_without_pool(tmp_path):
    _, lines = records(dt.datetime.now())
    assert invoke(tmp_path, ''.join(lines)) == 2


def test_budget_override(tmp_path, capsys):
    pool, lines = records(dt.datetime.now())
    content = pool + ''.join(lines)
    assert invoke(tmp_path, content) == 0
    before = capsys.readouterr().out
    assert invoke(tmp_path, content, ['--budget-for', 'acct_one=101']) == 1
    after = capsys.readouterr().out
    assert 'account=acct_one used=101' in after and 'remaining_days=0.00' in after
    assert next(x for x in before.splitlines() if x.startswith('account=acct_one')) != next(x for x in after.splitlines() if x.startswith('account=acct_one'))


@pytest.mark.parametrize('value', ['=3', 'acct=0', 'acct=-1', 'acct=x', 'acct', 'a b=4'])
def test_invalid_budget_override(value):
    with pytest.raises(SystemExit):
        runway.main(['--budget-start', '2026-01-01', '--budget-for', value])


def test_gate_scanner_flags_old_account_constant():
    assert _hits('ACCOUNTS = ("aliyun_a_vl", "aliyun_b_vl")')
