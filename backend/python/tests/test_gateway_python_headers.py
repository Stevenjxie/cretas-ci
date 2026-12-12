"""Run the production gateway header check in the Python PR gate."""
from pathlib import Path
import shutil
import subprocess
import sys

import pytest


GATEWAY = Path(__file__).resolve().parents[3] / "ops" / "nginx-gw-47"


def _check(directory):
    return subprocess.run(
        [sys.executable, str(GATEWAY / "gen.py"), "--check", str(directory)],
        capture_output=True,
        text=True,
        check=False,
    )


def test_gateway_python_headers():
    result = _check(GATEWAY)
    assert result.returncode == 0, result.stdout + result.stderr
    assert "Python proxy locations:" in result.stdout
    assert "with X-Forwarded-For:" in result.stdout


@pytest.fixture
def gateway_copy(tmp_path):
    for config in GATEWAY.glob("gw-*.conf"):
        shutil.copyfile(config, tmp_path / config.name)
    shutil.copytree(GATEWAY / "snippets", tmp_path / "snippets")
    return tmp_path


@pytest.mark.parametrize("target", ["cretas_python", "renamed_python", "$python_backend", "cretas_python$uri"])
def test_gateway_detects_missing_xff_through_alias_or_variable(gateway_copy, target):
    if target == "renamed_python":
        for config in gateway_copy.rglob("*.conf"):
            contents = config.read_text(encoding="utf-8")
            config.write_text(contents.replace("cretas_python", target), encoding="utf-8")
    location = gateway_copy / "gw-16-aiassist.conf"
    config = location.read_text(encoding="utf-8").replace(
        "proxy_pass http://cretas_python;", f"proxy_pass http://{target};",
    )
    if target == "$python_backend":
        config = config.replace("        proxy_pass http://$python_backend;",
                                "        set $python_backend cretas_python;\n"
                                "        proxy_pass http://$python_backend;")
    assert config.count("proxy_set_header X-Forwarded-For $remote_addr;") == 1
    location.write_text(config, encoding="utf-8")
    assert _check(gateway_copy).returncode == 0
    location.write_text(config.replace("        proxy_set_header X-Forwarded-For $remote_addr;\n", ""),
                        encoding="utf-8")

    result = _check(gateway_copy)
    assert result.returncode == 1, result.stdout + result.stderr
    assert "gw-16-aiassist.conf: location /api/food-kb/ requires exactly one X-Forwarded-For" in result.stderr


def test_gateway_rejects_appending_forwarded_for(gateway_copy):
    location = gateway_copy / "gw-16-aiassist.conf"
    config = location.read_text(encoding="utf-8").replace(
        "X-Forwarded-For $remote_addr", "X-Forwarded-For $proxy_add_x_forwarded_for",
    )
    location.write_text(config, encoding="utf-8")
    result = _check(gateway_copy)
    assert result.returncode == 1, result.stdout + result.stderr
    assert "gw-16-aiassist.conf: location /api/food-kb/ requires exactly one X-Forwarded-For" in result.stderr
