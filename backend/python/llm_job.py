"""CLI policy for corpus generation, replays and routed evaluations."""
import argparse
import logging
import os
import sys

from aliyun_switch import aliyun_enabled


def add_local_option(parser: argparse.ArgumentParser) -> None:
    # Never interpret --allow or an abbreviated argument as consent.
    parser.allow_abbrev = False
    parser.add_argument("--allow-local", action="store_true",
                        help="Allow local-only inference when Aliyun is off. Logs actual served_by per call.")


class _ServedOutput(logging.Handler):
    def emit(self, record: logging.LogRecord) -> None:
        # The router emits this on accepted completions, including nested service
        # calls and parallel tasks. Never log prompts, credentials or failed attempts.
        if record.msg == "[llm_served] %s/%s":
            print("served_by=%s/%s" % record.args, file=sys.stderr, flush=True)


def require_routed_job(allow_local: bool) -> None:
    if not aliyun_enabled():
        if not allow_local:
            print("Aliyun is switched off. Pass --allow-local for a local-only run.", file=sys.stderr)
            raise SystemExit(2)
        # Pin both in this CLI process before any .env or service bootstrap.
        os.environ["LLM_ALIYUN_ENABLED"] = "0"
        os.environ["LLM_ALIYUN_DECISION_ENABLED"] = "0"
    logger = logging.getLogger("common.llm_router")
    logger.setLevel(logging.INFO)
    if not any(isinstance(h, _ServedOutput) for h in logger.handlers):
        logger.addHandler(_ServedOutput())
