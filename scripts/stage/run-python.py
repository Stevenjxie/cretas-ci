"""Run the checked-out FastAPI app with a native Windows file lock."""

import hashlib
import json
import logging
import os
from pathlib import Path
import re
import sys
from contextvars import ContextVar


ask_id = ContextVar("stage_ask_id", default=None)
model_event = re.compile(
    r"\[llm_router\] (?:slot=[\w-]+|aliyun decision|decision) OK via ([\w-]+)/([\w.-]+)(?: \((?:\d+|None)ms model\))?"
    r"|\[llm_router_stream\] slot=[\w-]+ streaming via ([\w-]+)/([\w.-]+)"
)


def configure_stage_models(app, router):
    settings = json.loads(Path(__file__).with_name("ask-models.json").read_text(encoding="utf-8"))
    accounts = ("aliyun_a_vl", "aliyun_c_vl")
    fast = [(account, model) for model in settings["fast"] for account in accounts]
    quality = [(account, model) for model in settings["quality"] for account in accounts]
    decision = (accounts[1], settings["decision"])
    choice = ("openai", settings["choice"])
    allowed = set(fast + quality + [decision, choice])
    parity = (
        [pair for pair in router._FREE_FAST if pair[0] in accounts] == fast
        and [pair for pair in router._FREE_QUALITY if pair[0] in accounts] == quality
        and router.ALIYUN_DECISION_PAIR == decision
        and router.DECISION_CHOICE_PAIR == choice
        and bool(settings["banned"])
        and all(router.is_paid_denied(name) for name in settings["banned"])
    )
    original_refusal = router._refuse_reason

    def refuse(account, model, today=None):
        if (not parity or (account, model) not in allowed or router.is_paid_denied(model)
                or any(model.lower().startswith(name) for name in settings["banned"])):
            return "stage_model_not_approved"
        return original_refusal(account, model, today)

    router._refuse_reason = refuse

    @app.middleware("http")
    async def identify_ask(request, call_next):
        identity = request.headers.get("X-Correlation-ID", "")
        if not re.fullmatch(r"stage-ask-[a-f0-9-]{36}", identity):
            identity = None
        if request.method == "POST" and request.url.path == "/api/ai/intent/match":
            try:
                query = (await request.json()).get("query")
            except (ValueError, AttributeError):
                query = None
            if isinstance(query, str):
                identity = hashlib.sha256(query.strip().encode("utf-8")).hexdigest()
        token = ask_id.set(identity)
        try:
            return await call_next(request)
        finally:
            ask_id.reset(token)

    class ModelObservations(logging.Handler):
        def emit(self, record):
            identity = ask_id.get()
            if not identity:
                return
            matched = model_event.fullmatch(record.getMessage())
            if matched:
                account, model = matched.groups()[:2] if matched[1] else matched.groups()[2:]
                if (account, model) in allowed:
                    payload = {"identity": identity, "account": account, "model": model}
                    with open(os.environ["STAGE_ASK_OBSERVATIONS"], "a", encoding="utf-8") as target:
                        target.write(json.dumps(payload) + "\n")

    logging.getLogger(router.__name__).addHandler(ModelObservations())


def register_windows_flock():
    import msvcrt
    from types import ModuleType

    lock = ModuleType("fcntl")
    lock.LOCK_EX = 2
    lock.LOCK_NB = 4
    lock.LOCK_UN = 8
    operations = {lock.LOCK_EX | lock.LOCK_NB: msvcrt.LK_NBLCK, lock.LOCK_UN: msvcrt.LK_UNLCK}

    def flock(fd, operation):
        if hasattr(fd, "fileno"):
            fd = fd.fileno()
        if operation not in operations:
            raise ValueError("Stage supports only the app's exclusive nonblocking lock")
        previous = os.lseek(fd, 0, os.SEEK_CUR)
        try:
            os.lseek(fd, 0, os.SEEK_SET)
            msvcrt.locking(fd, operations[operation], 1)
        finally:
            os.lseek(fd, previous, os.SEEK_SET)

    lock.flock = flock
    sys.modules["fcntl"] = lock


if __name__ == "__main__":
    if os.name == "nt":
        register_windows_flock()
    sys.path.insert(0, os.getcwd())
    import uvicorn
    from main import app
    from common import llm_router

    configure_stage_models(app, llm_router)
    uvicorn.run(app, host="127.0.0.1", port=18083, workers=1)
