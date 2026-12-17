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
    r"\[llm_router\] (?:slot=[\w-]+ OK|aliyun decision OK|decision OK) via ([\w-]+)/([\w.:-]+)"
    r"(?: elapsed_ms=\d+ chain_ms=\d+(?: waited_ms=\d+)?| \((?:\d+|None)ms model\))?"
    r"|\[llm_router_stream\] slot=[\w-]+ streaming via ([\w-]+)/([\w.:-]+)"
)


def configure_stage_models(app, router):
    settings = json.loads(Path(__file__).with_name("ask-models.json").read_text(encoding="utf-8"))
    accounts = tuple(settings["accounts"]) if router.aliyun_enabled() or router.decision_cloud_enabled() else ()
    if not router.aliyun_enabled() or not router.decision_cloud_enabled():
        accounts += ("local_canada",)
    banned = tuple(settings["banned"])
    if not hasattr(router, "stage_allowed_pairs"):
        raise RuntimeError("Stage cannot start: common.llm_router has no stage_allowed_pairs(); the router changed, update the stage guard")
    if not banned or not all(router.is_paid_denied(name) for name in banned):
        raise RuntimeError("Stage cannot start: the router does not deny every banned model in ask-models.json")
    original_refusal = router._refuse_reason
    slots = [slot.value for slot in router.SLOT]

    def router_accepts_today(account, model):
        # Decision pairs are checked as workspace endpoints and the qwen4 text/vision grants per slot,
        # so a pair counts as usable if any way the router really calls it is not refused.
        attempts = [{}, {"workspace": True}] + [{"fallback_slot": slot} for slot in slots]
        return any(original_refusal(account, model, **kwargs) is None for kwargs in attempts)

    allowed = {
        pair for pair in router.stage_allowed_pairs()
        if pair[0] in accounts and not router.is_paid_denied(pair[1])
        and not any(pair[1].lower().startswith(name) for name in banned)
        and router_accepts_today(*pair)
    }
    if router.decision_choice_enabled():
        allowed.add(tuple(router.DECISION_CHOICE_PAIR))
    if not allowed:
        raise RuntimeError("Stage cannot start: the router returned no free model pairs for accounts " + ",".join(accounts))
    models_file = os.environ.get("STAGE_ASK_MODELS_FILE")
    if models_file:
        rows = [{"account": account, "model": model} for account, model in sorted(allowed)]
        Path(models_file).write_text(json.dumps(rows), encoding="utf-8")

    def refuse(account, model, *args, **kwargs):
        from common.stage_decision import enabled
        if (enabled() and (account, model) == ("aliyun_c_vl", "glm-5.4")
                and kwargs.get("fallback_slot") == "decision"):
            return original_refusal(account, model, *args, **kwargs)
        if ((account, model) not in allowed or router.is_paid_denied(model)
                or any(model.lower().startswith(name) for name in banned)):
            return "stage_model_not_approved"
        return original_refusal(account, model, *args, **kwargs)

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
