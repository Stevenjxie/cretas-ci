import datetime as dt
import gzip
import importlib.util
from pathlib import Path

import pytest

PATH = Path(__file__).resolve().parents[3] / "scripts/ops/qwen4_quota_runway.py"
spec = importlib.util.spec_from_file_location("qwen4_quota_runway", PATH)
runway = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runway)


def run(tmp_path, amount=100, missing=False, pool=False):
    log = tmp_path / "python-prod.log"
    now = dt.datetime.now()
    start = now.date().isoformat()
    if not missing:
        lines = [f"{now:%Y-%m-%d %H:%M:%S} ACTION_POOL_USAGE account={a} model=qwen4-35b-a3b prompt_tokens={amount} completion_tokens=1\n" for a in runway.ACCOUNTS]
        log.write_text("".join(lines) if not pool else f"{now:%Y-%m-%d %H:%M:%S} ACTION_LOGPROB_POOL pairs=x\n", encoding="utf-8")
    return runway.main(["--log", str(log), "--budget-start", start, "--alert-dir", str(tmp_path)])


def test_healthy(tmp_path, capsys):
    assert run(tmp_path) == 0
    assert "QWEN4_RUNWAY rc=0" in capsys.readouterr().out


def test_high_usage_alert(tmp_path):
    assert run(tmp_path, 900000) == 1
    assert "QWEN4_RUNWAY rc=1" in (tmp_path / "qwen4-quota-alerts.log").read_text(encoding="utf-8")


def test_unreadable_log_alert(tmp_path):
    assert run(tmp_path, missing=True) == 2
    assert "QWEN4_RUNWAY rc=2" in (tmp_path / "qwen4-quota-alerts.log").read_text(encoding="utf-8")


def test_pool_without_usage(tmp_path):
    assert run(tmp_path, pool=True) == 2


def test_rotated_gzip_is_counted(tmp_path, capsys):
    now = dt.datetime.now()
    stamp = now.strftime("%Y-%m-%d %H:%M:%S")
    log = tmp_path / "python-prod.log"
    log.write_text(f"{stamp} ACTION_LOGPROB_POOL pairs=x\n", encoding="utf-8")
    with gzip.open(str(log) + ".1.gz", "wt", encoding="utf-8") as f:
        for account in runway.ACCOUNTS:
            f.write(f"{stamp} ACTION_POOL_USAGE account={account} model=qwen4-35b-a3b prompt_tokens=200 completion_tokens=10\n")
    assert runway.main(["--log", str(log), "--budget-start", now.date().isoformat(), "--alert-dir", str(tmp_path)]) == 0
    assert "used=210" in capsys.readouterr().out
