"""Offline checks for CLI jobs, including scripts outside the Python service."""
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys

import pytest


ROOT = Path(__file__).resolve().parents[3]
PYTHON = ROOT / "backend/python"
PYTHON_JOBS = (
    "tests/test_foreign_object_concurrent.py",
    "tests/test_foreign_object_detection.py",
    "tests/test_foreign_object_v4.py",
    "tests/test_foreign_object_v5_cost.py",
    "tests/test_foreign_object_v6_stability.py",
    "tests/test_foreign_object_v7_final.py",
    "tests/test_foreign_object_zone_scan.py",
    "tests/test_all_llm_features.py",
    "backend/python/smartbi/tests/test_vl_simple.py",
    "backend/python/tests/eval_chat_template_intercept.py WORKTREE",
    "tests/intent-acceptance/adjudicate_v3.py vote --work unused",
    "tests/intent-acceptance/adjudicate_v3.py calibrate --work unused",
    "tests/intent-acceptance/adjudicate_v3_r2.py deepen --work unused",
    "tests/intent-acceptance/gen_workflow_set.py gen --work unused --catalog unused",
    "tests/intent-acceptance/gen_workflow_set.py label --work unused --catalog unused",
    "scripts/benchmark-llm-account.py",
    "scripts/probe-review-sku.py",
    "scripts/probe-llm-account.py",
    "scripts/test-all-models.py",
    "scripts/test-all-models-v2.py",
    "scripts/test-dashscope-speed.py",
    "scripts/finetune/gen_v7_synthetic.py",
    "scripts/finetune/shadow_adjudicate.py",
    "scripts/finetune/synthesize_weak_class_data.py",
    "scripts/finetune/zpd_label_batch.py",
    "scripts/food-kb/auto_annotate_ner.py",
    "scripts/food-kb/eval_answer_quality.py",
    "scripts/tools/generate_tool_tests.py",
    "scripts/phase2b/compare-embedding-models.py",
    "scripts/jev-oss-eval/run_backend.py bailian",
    "scripts/jev-oss-eval/sim/bailian.py",
    "scripts/jev-oss-eval/sim/mine_eval.py --teacher-remote",
    "scripts/jev-oss-eval/sim/remote_teacher.py",
    "scripts/jev-oss-eval/sim/embedding_bench.py api:qwen3.7-text-embedding",
    "tools/gen_dish_images.py",
    "backend/python/scripts/probe_llm_registry.py",
    "backend/python/scripts/generate_synonyms.py",
    "backend/python/scripts/precompute_demo_dashboard_insights.py",
    "backend/python/scripts/sweep_agent_insight_warmup.py",
    "backend/python/scripts/corpus_judge.py --cross-family --judge-family qwen",
    "backend/python/smartbi/scripts/minimal_safe_set_liveness.py",
)
SHELL_JOBS = (
    "scripts/cron/probe-llm-registry.sh",
    "scripts/cron/llm-provider-health-daily.sh",
    "scripts/deploy/llm-router-billing-canary.sh",
    "scripts/update-server-models.sh",
    "scripts/test-all-models.sh",
)
# Do not let a broken guard on a batch script contact a server or spawn ssh.
RUN_JOB = """
import runpy, sys
from pathlib import Path
def offline(event, args):
    if event in ("socket.connect", "socket.getaddrinfo", "os.system"):
        raise AssertionError(event)
    if event == "subprocess.Popen" and Path(args[0] or "").stem.lower() in {"ssh", "scp", "curl"}:
        raise AssertionError(event)
sys.addaudithook(offline)
sys.argv = sys.argv[1:]
sys.path.insert(0, str(Path(sys.argv[0]).resolve().parent))
runpy.run_path(sys.argv[0], run_name="__main__")
"""


@pytest.mark.parametrize("job", PYTHON_JOBS + SHELL_JOBS)
def test_cli_refuses_before_io(job, tmp_path):
    env = {key: value for key, value in os.environ.items() if key.upper() in {"SYSTEMROOT", "PATH", "WINDIR"}}
    env["PYTHONUTF8"] = "1"
    if job in SHELL_JOBS:
        # Only shell builtins available, even if the entry guard is removed.
        command = [shutil.which("bash") or "bash", job]
        env["PATH"] = str(tmp_path)
    else:
        env["PYTHONPATH"] = str(PYTHON)
        command = [sys.executable, "-c", RUN_JOB, *job.split()]
    result = subprocess.run(command, cwd=ROOT, env=env, capture_output=True, timeout=15)
    assert result.returncode == 2
    assert result.stdout == b""
    assert len(result.stderr.splitlines()) == 1
    assert b"Aliyun is switched off" in result.stderr


def test_cached_bailian_client_checks_switch_on_every_retry(monkeypatch):
    module = runpy.run_path(str(ROOT / "scripts/jev-oss-eval/sim/bailian.py"))
    client = module["client"]
    fake = object()
    monkeypatch.setitem(client.__globals__, "_client", fake)
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    assert client() is fake
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "true")
    with pytest.raises(SystemExit) as reason:
        client()
    assert reason.value.code == 2


def test_intent_eval_blocks_credential_lookup_and_cached_sender(monkeypatch):
    directory = ROOT / "tests/intent-acceptance"
    monkeypatch.syspath_prepend(str(directory))
    monkeypatch.delitem(sys.modules, "creds", raising=False)
    monkeypatch.delenv("LLM_ALIYUN_ENABLED", raising=False)
    client = runpy.run_path(str(directory / "llm_client.py"))
    monkeypatch.setattr(subprocess, "run", lambda *a, **k: pytest.fail("SSH"))
    with pytest.raises(SystemExit) as reason:
        client["LLM"]("aliyun", "qwen-max", 1)
    assert reason.value.code == 2
    monkeypatch.setattr(client["creds"], "aliyun", lambda _: ("", "https://example.invalid"))
    cached = client["LLM"]("aliyun", "qwen-max", 1)
    monkeypatch.setattr("urllib.request.urlopen", lambda *a, **k: pytest.fail("HTTP"))
    with pytest.raises(SystemExit) as reason:
        cached.chat("system", "question")
    assert reason.value.code == 2


def test_eval_settings_cannot_opt_in(monkeypatch, tmp_path):
    module = runpy.run_path(str(ROOT / "tests/semantic-read/decision_eval_transport.py"))
    config = tmp_path / "eval-settings"
    config.write_text("LLM_ALIYUN_ENABLED=1\nLLM_TEST_OPTION=ok", encoding="utf-8")
    monkeypatch.delenv("LLM_ALIYUN_ENABLED", raising=False)
    monkeypatch.setenv("LLM_TEST_OPTION", "")
    module["load_llm_env"](str(config))
    assert "LLM_ALIYUN_ENABLED" not in os.environ
    assert os.environ["LLM_TEST_OPTION"] == "ok"
