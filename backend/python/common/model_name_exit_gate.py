"""模型 / 提供商名出口闸 (AI-NAME-EXIT-GATE-1130; Steve 11-24「AI 按能力等级卖, 不露模型名」)。

输出安全闸, 不是句意规则: 不看用户问了什么、不拦截提问, 只把发给前端的 AI 文字里出现的模型名 /
提供商名改写成中性称呼 (模型 → 「白垩纪 AI」, 提供商 → 「白垩纪」)。

名单只在 ``model_name_exit_gate.json`` 一处; 它是 Java ``resources/ai/model-name-exit-gate.json`` 的逐字副本,
``tests/test_model_name_exit_gate.py`` 钉住两份一致。匹配规则与 Java ``ModelNameExitGate`` 相同:
拉丁名大小写不敏感、左右不紧挨 ASCII 字母、版本尾巴一起换; 中文名整词; 「豆包」只在上下文词旁改写。

出口: :class:`ModelNameExitGateMiddleware` 挂在 FastAPI 应用上 (main.py), 只作用于 AI 文字路由前缀
(``/api/smartbi``、``/api/chat``、``/api/insight``、``/api/analysis``), 排除管理端 (``/api/smartbi/admin``
本来就要列模型用量)。JSON 响应改写所有字符串值 (键不动, 没命中就原字节下发); SSE 按事件改写 data 里的
字符串, 结尾像名字开头 (「Ki」) 的那一事件先扣住, 下一同名事件到了再拼上判断, 所以名字切在两个事件之间也认。

可观测: 每次改写一行 ``[model-name-gate]`` 日志 (出口名、个数、累计数, 不打印回答); :func:`rewrite_count`。
"""
from __future__ import annotations

import codecs
import json
import logging
import re
import threading
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

logger = logging.getLogger(__name__)

_TERMS_FILE = Path(__file__).with_name("model_name_exit_gate.json")
_MAX_LATIN_HOLD = 80


def _load() -> Dict[str, Any]:
    with open(_TERMS_FILE, "r", encoding="utf-8") as f:
        return json.load(f)


_CFG = _load()
NEUTRAL_MODEL: str = _CFG["neutral"]["model"]
NEUTRAL_PROVIDER: str = _CFG["neutral"]["provider"]

_REPLACEMENT: Dict[str, str] = {}
_LATIN: List[str] = []
_CJK: List[str] = []
for _kind, _neutral in (("model", NEUTRAL_MODEL), ("provider", NEUTRAL_PROVIDER)):
    for _t in _CFG["latin"][_kind]:
        _LATIN.append(_t.lower())
        _REPLACEMENT[_t.lower()] = _neutral
    for _t in _CFG["cjk"][_kind]:
        _CJK.append(_t)
        _REPLACEMENT[_t] = _neutral
_CTX_TERMS: List[str] = list(_CFG["context_only"]["model"])
for _t in _CTX_TERMS:
    _REPLACEMENT[_t] = NEUTRAL_MODEL
_BEFORE: List[str] = list(_CFG["context_only"]["before"])
_AFTER: List[str] = list(_CFG["context_only"]["after"])

for _lst in (_LATIN, _CJK, _BEFORE, _AFTER, _CTX_TERMS):
    _lst.sort(key=len, reverse=True)

_CJK_TRIGGERS: List[str] = list(_CJK) + [b + t for t in _CTX_TERMS for b in _BEFORE] + [t + a for t in _CTX_TERMS for a in _AFTER]


def _alt(terms: List[str]) -> str:
    return "|".join(re.escape(t) for t in terms)


_PATTERN = re.compile(
    r"(?<![A-Za-z])(?P<lat>" + _alt(_LATIN) + r")(?![A-Za-z])(?:[-_.][A-Za-z0-9]+|[0-9][A-Za-z0-9]*)*"
    + r"|(?P<ctxb>" + _alt(_BEFORE) + r")(?P<ctxbt>" + _alt(_CTX_TERMS) + r")"
    + r"|(?P<ctxat>" + _alt(_CTX_TERMS) + r")(?=" + _alt(_AFTER) + r")"
    + r"|(?P<cjk>" + _alt(_CJK) + r")",
    re.IGNORECASE,
)
_NM = re.escape(NEUTRAL_MODEL)
_DUPLICATE = re.compile(_NM + r"(?:[ \t]*[/、,，][ \t]*" + _NM + r"|[ \t]+" + _NM + r")+")

_lock = threading.Lock()
_rewrites = 0


def rewrite_count() -> int:
    """进程内累计改写个数。"""
    return _rewrites


def _count(hits: int, exit_name: str) -> None:
    global _rewrites
    with _lock:
        _rewrites += hits
        total = _rewrites
    logger.info("[model-name-gate] rewrote %d model/provider name(s) exit=%s total=%d", hits, exit_name, total)


def rewrite(text: Any, exit_name: str = "python") -> Any:
    """改写一段文字; 非字符串 / 没命中时原样返回。"""
    if not isinstance(text, str) or not text:
        return text
    hits = 0

    def _sub(m: "re.Match[str]") -> str:
        nonlocal hits
        hits += 1
        if m.group("lat") is not None:
            return _REPLACEMENT.get(m.group("lat").lower(), NEUTRAL_MODEL)
        if m.group("ctxb") is not None:
            return m.group("ctxb") + _REPLACEMENT.get(m.group("ctxbt"), NEUTRAL_MODEL)
        if m.group("ctxat") is not None:
            return _REPLACEMENT.get(m.group("ctxat"), NEUTRAL_MODEL)
        return _REPLACEMENT.get(m.group("cjk"), NEUTRAL_MODEL)

    out = _PATTERN.sub(_sub, text)
    if not hits:
        return text
    out = _DUPLICATE.sub(NEUTRAL_MODEL, out)
    _count(hits, exit_name)
    return out


def _is_letter(c: str) -> bool:
    return ("A" <= c <= "Z") or ("a" <= c <= "z")


def _is_run(c: str) -> bool:
    return _is_letter(c) or ("0" <= c <= "9") or c in "._-"


def _latin_candidate(s: str) -> bool:
    for t in _LATIN:
        if t.startswith(s):
            return True
        if s.startswith(t) and (len(s) == len(t) or not _is_letter(s[len(t)])):
            return True
    return False


def hold_length(buf: str) -> int:
    """结尾可能是名字开头的长度 (要先扣住等下一片)。与 Java ``ModelNameExitGate.holdLength`` 相同。"""
    n = len(buf)
    hold = 0
    run_start = n
    while run_start > 0 and _is_run(buf[run_start - 1]) and n - run_start < _MAX_LATIN_HOLD:
        run_start -= 1
    for p in range(run_start, n):
        if p > run_start and _is_letter(buf[p - 1]):
            continue
        if _latin_candidate(buf[p:].lower()):
            hold = n - p
            break
    for trig in _CJK_TRIGGERS:
        for ln in range(min(len(trig) - 1, n), hold, -1):
            if trig[:ln].lower() == buf[n - ln:].lower():
                hold = ln
                break
    return hold


class StreamRewriter:
    """一条流一个实例: feed 返回可安全下发的部分, flush 放出扣住的结尾。"""

    def __init__(self, exit_name: str) -> None:
        self._exit = exit_name
        self._pending = ""

    def feed(self, chunk: str) -> str:
        buf = self._pending + (chunk or "")
        h = hold_length(buf)
        self._pending = buf[len(buf) - h:] if h else ""
        ready = buf[: len(buf) - h]
        return rewrite(ready, self._exit) if ready else ""

    def flush(self) -> str:
        rest, self._pending = self._pending, ""
        return rewrite(rest, self._exit) if rest else ""


def rewrite_json(node: Any, exit_name: str) -> Tuple[Any, bool]:
    """所有字符串值 (不含键) 改写; 返回 (新结构, 是否有改动)。"""
    if isinstance(node, str):
        out = rewrite(node, exit_name)
        return out, out is not node
    if isinstance(node, dict):
        changed = False
        res = {}
        for k, v in node.items():
            nv, c = rewrite_json(v, exit_name)
            changed |= c
            res[k] = nv
        return (res if changed else node), changed
    if isinstance(node, list):
        changed = False
        res_l = []
        for v in node:
            nv, c = rewrite_json(v, exit_name)
            changed |= c
            res_l.append(nv)
        return (res_l if changed else node), changed
    return node, False


# ---------------------------------------------------------------- SSE

_Path = Tuple[Any, ...]


def _leaves(node: Any, path: _Path = ()) -> List[_Path]:
    if isinstance(node, str):
        return [path]
    if isinstance(node, dict):
        return [p for k, v in node.items() for p in _leaves(v, path + (k,))]
    if isinstance(node, list):
        return [p for i, v in enumerate(node) for p in _leaves(v, path + (i,))]
    return []


def _get(node: Any, path: _Path) -> Any:
    for k in path:
        node = node[k]
    return node


def _set(node: Any, path: _Path, value: Any) -> Any:
    if not path:
        return value
    node[path[0]] = _set(node[path[0]], path[1:], value)
    return node


class _Event:
    """一个 SSE 事件: 非 data 行原样保留, data 行合起来解析 (JSON 或纯文字)。"""

    def __init__(self, raw: str) -> None:
        self.raw = raw
        self.name = "message"
        self.before: List[str] = []
        self.after: List[str] = []
        data_lines: List[str] = []
        for line in raw.split("\n"):
            if line.startswith("data:"):
                d = line[5:]
                data_lines.append(d[1:] if d.startswith(" ") else d)
                continue
            if line.startswith("event:"):
                self.name = line[6:].strip()
            (self.after if data_lines else self.before).append(line)
        self.has = bool(data_lines)
        self.is_json = False
        self.obj: Any = None
        if data_lines:
            data = "\n".join(data_lines)
            try:
                self.obj = json.loads(data)
                self.is_json = True
            except ValueError:
                self.obj = data
        self.changed = False
        self.tails: Dict[_Path, str] = {}

    def has_data(self) -> bool:
        return self.has

    def render(self) -> str:
        if not self.changed:
            return self.raw
        data = json.dumps(self.obj, ensure_ascii=False) if self.is_json else str(self.obj)
        return "\n".join(self.before + ["data: " + d for d in data.split("\n")] + self.after)


class SseRewriter:
    """按事件改写 SSE 文字流 (输入输出都是 str; 事件以空行分隔)。"""

    def __init__(self, exit_name: str) -> None:
        self._exit = exit_name
        self._buf = ""
        self._pending: Optional[_Event] = None

    def _string_leaf(self, ev: _Event, path: _Path) -> Optional[str]:
        try:
            v = _get(ev.obj, path)
        except (KeyError, IndexError, TypeError):
            return None
        return v if isinstance(v, str) else None

    def _process(self, ev: _Event, final: bool) -> str:
        out = ""
        prev = self._pending
        self._pending = None
        if prev is not None:
            for path, tail in prev.tails.items():
                cur = self._string_leaf(ev, path) if (ev.name == prev.name and ev.has_data()) else None
                if cur is not None:
                    ev.obj = _set(ev.obj, path, tail + cur)
                    ev.changed = True
                else:
                    prev.obj = _set(prev.obj, path, _get(prev.obj, path) + rewrite(tail, self._exit))
            prev.tails = {}
            out += prev.render() + "\n\n"
        if ev.has_data():
            for path in _leaves(ev.obj):
                s = _get(ev.obj, path)
                h = 0 if final else hold_length(s)
                head, tail = (s[: len(s) - h], s[len(s) - h:]) if h else (s, "")
                new = rewrite(head, self._exit) if head else head
                if tail:
                    ev.tails[path] = tail
                if new != s:
                    ev.obj = _set(ev.obj, path, new)
                    ev.changed = True
        if ev.tails:
            self._pending = ev
            return out
        return out + ev.render() + "\n\n"

    def feed(self, text: str) -> str:
        self._buf += text
        out = ""
        while True:
            i = self._buf.find("\n\n")
            if i < 0:
                break
            raw, self._buf = self._buf[:i], self._buf[i + 2:]
            out += self._process(_Event(raw), final=False)
        return out

    def finish(self) -> str:
        out = ""
        if self._buf:
            raw, self._buf = self._buf, ""
            # 末尾没有空行分隔的残段: 照常改写, 不补分隔符
            rendered = self._process(_Event(raw), final=True)
            out += rendered[:-2] if rendered.endswith("\n\n") and not raw.endswith("\n\n") else rendered
        elif self._pending is not None:
            prev, self._pending = self._pending, None
            for path, tail in prev.tails.items():
                prev.obj = _set(prev.obj, path, _get(prev.obj, path) + rewrite(tail, self._exit))
            prev.tails = {}
            out += prev.render() + "\n\n"
        return out


# ---------------------------------------------------------------- ASGI middleware

DEFAULT_INCLUDE = ("/api/smartbi", "/api/chat", "/api/insight", "/api/analysis")
DEFAULT_EXCLUDE = ("/api/smartbi/admin",)


def _header(headers: List[Tuple[bytes, bytes]], name: bytes) -> str:
    for k, v in headers:
        if k.lower() == name:
            return v.decode("latin-1")
    return ""


class ModelNameExitGateMiddleware:
    """纯 ASGI 中间件 (不用 BaseHTTPMiddleware, 免得把 SSE 攒成整包)。"""

    def __init__(self, app, include=DEFAULT_INCLUDE, exclude=DEFAULT_EXCLUDE, exit_name: str = "python-http") -> None:
        self.app = app
        self.include = tuple(include)
        self.exclude = tuple(exclude)
        self.exit_name = exit_name

    def _applies(self, path: str) -> bool:
        return any(path == p or path.startswith(p + "/") for p in self.include) and not any(
            path == p or path.startswith(p + "/") for p in self.exclude)

    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http" or not self._applies(scope.get("path", "")):
            await self.app(scope, receive, send)
            return

        state: Dict[str, Any] = {"mode": None, "start": None, "body": [], "sse": None, "decoder": None}

        async def send_wrapper(message):
            mtype = message["type"]
            if mtype == "http.response.start":
                headers = list(message.get("headers") or [])
                ctype = _header(headers, b"content-type").lower()
                if _header(headers, b"content-encoding"):
                    state["mode"] = "pass"
                elif "text/event-stream" in ctype:
                    state["mode"] = "sse"
                    state["sse"] = SseRewriter(self.exit_name + "-sse")
                    state["decoder"] = codecs.getincrementaldecoder("utf-8")(errors="replace")
                    message = dict(message)
                    message["headers"] = [(k, v) for k, v in headers if k.lower() != b"content-length"]
                elif "application/json" in ctype:
                    state["mode"] = "json"
                    state["start"] = message
                    return
                else:
                    state["mode"] = "pass"
                await send(message)
                return
            if mtype != "http.response.body":
                await send(message)
                return
            mode = state["mode"]
            more = message.get("more_body", False)
            body = message.get("body", b"")
            if mode == "json":
                state["body"].append(body)
                if more:
                    return
                raw = b"".join(state["body"])
                out = raw
                try:
                    obj = json.loads(raw.decode("utf-8"))
                    new, changed = rewrite_json(obj, self.exit_name + "-json")
                    if changed:
                        out = json.dumps(new, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
                except (ValueError, UnicodeDecodeError):
                    out = raw
                start = dict(state["start"])
                start["headers"] = [(k, v) for k, v in (start.get("headers") or []) if k.lower() != b"content-length"]
                start["headers"].append((b"content-length", str(len(out)).encode("latin-1")))
                await send(start)
                await send({"type": "http.response.body", "body": out, "more_body": False})
                return
            if mode == "sse":
                text = state["decoder"].decode(body, final=not more)
                out = state["sse"].feed(text)
                if not more:
                    out += state["sse"].finish()
                await send({"type": "http.response.body", "body": out.encode("utf-8"), "more_body": more})
                return
            await send(message)

        await self.app(scope, receive, send_wrapper)
