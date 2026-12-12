#!/usr/bin/env python3
"""Probe the registered free-quota models of an A or C account.

Usage: python scripts/probe-llm-account.py [aliyun_a|aliyun_c]
Exit codes: 0 healthy, 1 problems found, 2 no valid reading.
"""
import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "backend" / "python"))
from aliyun_switch import require_aliyun_script  # noqa: E402

if __name__ == "__main__":
    require_aliyun_script()

from scripts.probe_llm_registry import main as probe_registry  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("account", nargs="?", default="aliyun_a", choices=("aliyun_a", "aliyun_c"))
    return probe_registry(f"{parser.parse_args().account}_vl")


if __name__ == "__main__":
    raise SystemExit(main())
