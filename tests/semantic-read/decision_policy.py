"""Offline policy simulation over calibration signals (line E). No model calls.

``outcome()`` mirrors ``Orchestrator._match_merged`` + ``_result_from_probs`` for one turn
given the recorded merged understanding and Choice distribution. The mirror is pinned to
the real orchestrator by ``test_ai_decision_policy_mirror.py`` (same inputs through both must give
the same outcome), so a threshold chosen here is the threshold the live code applies.
"""
from __future__ import annotations

import argparse
import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2] / 'backend' / 'python'))
from ai.matcher.decision import CLARIFY_KEY, NONE_KEY, is_unique_choice_winner  # noqa: E402

EQUIVALENT = {'ORDER_LIST': {'ORDER_STATUS'}}
AUTO = 0.80  # AIConfig.decision_auto_threshold


def choice_outcome(probs, force_clarify=False, purpose='CURRENT'):
    full_probs = probs or {}
    probs = dict(full_probs)
    p_none = probs.pop(NONE_KEY, 0.0)
    p_clar = 1.0 if force_clarify else probs.pop(CLARIFY_KEY, 0.0)
    probs.pop(CLARIFY_KEY, None)
    ranked = sorted(probs.items(), key=lambda kv: -kv[1])
    top = ranked[0][1] if ranked else 0.0
    if not force_clarify and p_none >= 0.5 and p_none > top and p_none >= p_clar:
        return 'NONE', None
    if p_none >= max(top, p_clar) or not ranked:
        return 'CLARIFY', None
    if force_clarify or p_clar >= top:
        can_show = purpose in ('CURRENT', 'UNRESOLVED') and sum(p > 0 for _, p in ranked) >= 2
        return 'CLARIFY', ranked[0][0] if can_show else None
    if top < AUTO:
        return 'CLARIFY', ranked[0][0]
    if not is_unique_choice_winner(ranked[0][0], full_probs):
        return 'CLARIFY', None
    return 'EXECUTE', ranked[0][0]


def outcome(u, choice, clarify_t, choice_below):
    """-> (kind, intent, choice_called). kind in EXECUTE / CLARIFY / NONE / FALLBACK."""
    if u is None:
        return 'FALLBACK', None, False
    if u['act'] == 'CANCEL':
        return 'NONE', None, False
    restricted = u['purpose'] != 'CURRENT'
    stopped = 'CLARIFY' if restricted else 'FALLBACK'
    if not (u['target'] or u['candidates'] or u['alternatives']):
        return stopped, None, False
    clarify = u['act'] == 'NEED_CLARIFY' or u['clarify_probability'] >= clarify_t
    need = clarify or u['target'] is None or u['confidence'] < choice_below
    if not need:
        return 'EXECUTE', u['target'], False
    if not choice:
        return stopped, None, True
    if not clarify and u['target']:
        if max(choice, key=choice.get) == u['target'] and is_unique_choice_winner(u['target'], choice):
            return 'EXECUTE', u['target'], True
    kind, intent = choice_outcome(choice, force_clarify=clarify, purpose=u['purpose'])
    return kind, intent, True


def expected(r):
    act = r.get('gold_act')
    if act == 'NEED_CLARIFY':
        return 'CLARIFY'
    if act == 'CANCEL':
        return 'NONE'
    return 'EXECUTE'


def allowed(gold):
    return {gold} | EQUIVALENT.get(gold, set())


def score(rows, clarify_t, choice_below):
    n = len(rows)
    should = [r for r in rows if expected(r) == 'CLARIFY']
    should_not = [r for r in rows if expected(r) != 'CLARIFY']
    res = dict(n=n, missed=0, false=0, goal_ok=0, goal_n=0, exec_ok=0, choice_calls=0, cancel_ok=0, cancel_n=0)
    for r in rows:
        kind, intent, called = outcome(r.get('understand'), r.get('choice'), clarify_t, choice_below)
        res['choice_calls'] += called
        exp = expected(r)
        if exp == 'CLARIFY' and kind != 'CLARIFY':
            res['missed'] += 1
        if exp != 'CLARIFY' and kind == 'CLARIFY':
            res['false'] += 1
        if exp == 'EXECUTE':
            res['goal_n'] += 1
            res['goal_ok'] += kind in ('EXECUTE', 'CLARIFY') and intent in allowed(r['gold_intent'])
            res['exec_ok'] += kind == 'EXECUTE' and intent in allowed(r['gold_intent'])
        if exp == 'NONE':
            res['cancel_n'] += 1
            res['cancel_ok'] += kind == 'NONE'
    res['should'], res['should_not'] = len(should), len(should_not)
    return res


def main():
    p = argparse.ArgumentParser()
    p.add_argument('signals', type=pathlib.Path)
    a = p.parse_args()
    rows = [json.loads(x) for x in a.signals.read_text('utf-8').splitlines() if x.strip()]
    for part in ('ALL', 'M', 'C'):
        sub = [r for r in rows if part == 'ALL' or r['part'] == part]
        print('==', part, len(sub))
        for ct in (0.3, 0.4, 0.5, 0.6, 0.7):
            for cb in (0.6, 0.7, 0.8, 0.9, 1.01):
                s = score(sub, ct, cb)
                print(f"clarify>={ct} choice<{cb}: missed {s['missed']}/{s['should']} false {s['false']}/{s['should_not']} "
                      f"goal {s['goal_ok']}/{s['goal_n']} exec {s['exec_ok']}/{s['goal_n']} cancel {s['cancel_ok']}/{s['cancel_n']} "
                      f"choice {s['choice_calls']}/{s['n']}")


if __name__ == '__main__':
    main()
