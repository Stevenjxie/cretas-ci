#!/usr/bin/env python3
"""Render a review-only Linux service for an isolated demo slot.

This module deliberately does not invoke systemctl, Docker, SSH, or any
gateway deployment command. The generated files are operator-review inputs.
"""
from __future__ import annotations

import argparse
import ast
import os
import re
import sys
from pathlib import Path

CODE_DIR = '/opt/cretas/f006-demo-sandbox/code'
RUNTIME_DIR = '/var/lib/cretas/f006-demo-sandbox/runtime'
CONFIG_PATH = RUNTIME_DIR + '/runtime.private.json'
PYTHON_BIN = '/opt/cretas/f006-demo-sandbox/venv/bin/python'
MANAGER_URL = 'http://127.0.0.1:10041'
SERVICE_NAME = 'cretas-f006-demo-sandbox.service'
GATEWAY_REVIEW_NAME = 'cretas-f006-demo-sandbox.gateway.env.review'


def _check_python(path=PYTHON_BIN):
    """Require a dedicated Python >=3.9 interpreter without starting it."""
    if str(path) != PYTHON_BIN:
        raise ValueError('sandbox service must use the fixed private venv interpreter')
    # The target host owns the venv. Generation only validates the local
    # interpreter when it happens to be present; it never installs or runs it.
    if Path(path).is_file():
        import subprocess
        result = subprocess.run([str(path), '-c', 'import sys; print(sys.version_info[:2])'],
                                check=True, capture_output=True, text=True)
        major, minor = ast.literal_eval(result.stdout.strip())
    else:
        major, minor = sys.version_info[:2]
    if (major, minor) < (3, 9):
        raise RuntimeError('sandbox service requires Python >= 3.9')


def render_systemd_unit(slot='f006'):
    """Return a loopback-only manager unit with no secret arguments."""
    _check_python()
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,31}', slot) or slot == 'runtime':
        raise ValueError('invalid slot name')
    runtime_dir = RUNTIME_DIR if slot == 'f006' else str(Path(RUNTIME_DIR).parent / slot).replace('\\', '/')
    config_path = runtime_dir + '/runtime.private.json'
    return f'''[Unit]
Description=Cretas {slot.upper()} demo sandbox manager (review-only template)
After=network-online.target docker.service
Wants=network-online.target
Requires=docker.service

[Service]
Type=simple
User=root
Group=root
WorkingDirectory={CODE_DIR}
ExecStart={PYTHON_BIN} {CODE_DIR}/runtime.py --config {config_path}
Restart=on-failure
RestartSec=5s
NoNewPrivileges=true
UMask=0077
PrivateTmp=true
ProtectHome=true
ProtectSystem=strict
ReadOnlyPaths={CODE_DIR}
ReadWritePaths={runtime_dir}
RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6
Environment=PYTHONUNBUFFERED=1

[Install]
WantedBy=multi-user.target
'''


def render_gateway_review_env():
    """Return blue/green gateway values as a review-only local env file."""
    return '''# REVIEW ONLY: apply separately to blue and green gateway env during review.
# This file is not installed, sourced, or sent to a remote host by this tool.
# The blank control-key value is an explicit review placeholder, never a key.
CRETAS_DEMO_SANDBOX_ENABLED=false
CRETAS_DEMO_SANDBOX_MANAGER_BASE_URL=http://127.0.0.1:10041
CRETAS_DEMO_SANDBOX_CONTROL_KEY=
'''


def write_review_files(output_dir, slot='f006'):
    """Write only local, review-labelled files and return their paths."""
    output = Path(output_dir).expanduser().resolve()
    if not output.is_absolute() or output == Path('/'):
        raise ValueError('review output directory must be a private local directory')
    output.mkdir(parents=True, exist_ok=True)
    rendered = render_systemd_unit(slot)
    unit = output / f'cretas-{slot}-demo-sandbox.service'
    unit.write_text(rendered, encoding='utf-8')
    os.chmod(unit, 0o644)
    if slot != 'f006':
        return {'service': unit}
    gateway = output / GATEWAY_REVIEW_NAME
    gateway.write_text(render_gateway_review_env(), encoding='utf-8')
    os.chmod(gateway, 0o600)
    return {'service': unit, 'gateway_env_review': gateway}


def main(argv=None):
    parser = argparse.ArgumentParser(description='render a review-only Linux sandbox manager unit')
    parser.add_argument('--output-dir', required=True)
    parser.add_argument('--slot', default='f006')
    args = parser.parse_args(argv)
    files = write_review_files(args.output_dir, args.slot)
    print('\n'.join(f'{key}={value}' for key, value in files.items()))


if __name__ == '__main__':
    main()
