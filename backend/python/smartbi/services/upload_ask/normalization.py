"""Canonical text and bidirectional offsets for matching upload literals."""
from dataclasses import dataclass
from unicodedata import combining, normalize


def canonical(value):
    return normalize("NFKC", str(value)).casefold()


@dataclass(frozen=True)
class Normalized:
    text: str
    spans: tuple[tuple[int, int], ...]

    def original(self, start, end):
        return self.spans[start][0], self.spans[end - 1][1]


def with_offsets(text):
    # Normalize starter + combining marks together. The prefix fallback handles
    # compositions across starters (for example Hangul Jamo).
    chunks, spans, start = [], [], 0
    for end in range(1, len(text) + 1):
        if end < len(text) and combining(text[end]):
            continue
        chunk = canonical(text[start:end])
        chunks.append(chunk)
        spans.extend([(start, end)] * len(chunk))
        start = end
    full = canonical(text)
    if "".join(chunks) == full:
        return Normalized(full, tuple(spans))
    previous, spans = "", []
    for end in range(1, len(text) + 1):
        current = canonical(text[:end])
        shared = 0
        while shared < min(len(previous), len(current)) and previous[shared] == current[shared]:
            shared += 1
        start = spans[shared][0] if shared < len(spans) else end - 1
        spans[shared:] = [(start, end)] * (len(current) - shared)
        previous = current
    return Normalized(full, tuple(spans))


def latin_name_boundary(text, start, end, lexical_spans=()):
    """A Latin name can end where a recognized date or code suffix starts."""
    def joined(left, right):
        return left.isascii() and right.isascii() and left.isalnum() and right.isalnum()

    before = start and joined(text[start - 1], text[start]) and start not in lexical_spans
    after = end < len(text) and joined(text[end - 1], text[end]) and end not in lexical_spans
    return not (before or after)
