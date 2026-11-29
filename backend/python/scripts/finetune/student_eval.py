"""Score task outcomes and distinct-score acceptance thresholds."""
import argparse
import json
import math
import sys
from collections import defaultdict
from itertools import groupby

from student_cases import digest  # sets up access to existing finetune helpers
from ctx_student import wilson
from distill_common import read_jsonl


def rate(k, n):
    return {'correct': k, 'n': n, 'rate': k / n if n else None, 'wilson95': wilson(k, n)}


def same_outcome(expected, predicted):
    # JSON canonicalisation also distinguishes boolean, numeric and string values.
    return isinstance(predicted, dict) and digest(expected) == digest(predicted)


def curve(scored, min_accuracy=.98):
    total = len(scored)
    eligible = [(score, correct) for score, correct in scored if score is not None]
    points = sorted(eligible, reverse=True)
    best = None
    correct = count = 0
    for threshold, tied in groupby(points, key=lambda pair: pair[0]):
        outcomes = [ok for _, ok in tied]
        count += len(outcomes)
        correct += sum(outcomes)
        if correct / count >= min_accuracy:
            best = {'threshold': threshold, 'accuracy': rate(correct, count), 'coverage': rate(count, total)}
    return best or {'threshold': None, 'accuracy': rate(0, 0), 'coverage': rate(0, total)}


def evaluate(rows, predictions, *, threshold=None):
    if not rows:
        raise ValueError('No evaluation rows')
    if threshold is not None and not (0 <= threshold <= 1 and math.isfinite(threshold)):
        raise ValueError('Threshold must be in [0, 1]')
    index = {r['id']: r for r in predictions}
    if len(index) != len(predictions) or set(index) - {r['id'] for r in rows}:
        raise ValueError('Duplicate or unexpected prediction IDs')
    if len({r['id'] for r in rows}) != len(rows):
        raise ValueError('Duplicate gold IDs')
    slices = defaultdict(list)
    for row in rows:
        pred = index.get(row['id'], {})
        outcome = pred.get('outcome')
        score = pred.get('score')
        if score is not None and (type(score) not in {float, int} or not math.isfinite(score) or not 0 <= score <= 1):
            raise ValueError(f"Invalid score for {row['id']}")
        correct = same_outcome(row['target'], outcome)
        action = outcome.get('action') if isinstance(outcome, dict) else None
        if correct and row['kind'] == 'upload' and action == 'execute':
            truth = row.get('evidence', {}).get('truth', {})
            if truth and 'result' in truth:
                correct = same_outcome(truth['result'], pred.get('result'))
        # A write proposal, refusal or question is never an automatic answer.
        auto = score if row['kind'] != 'write' and action in {'execute', 'select', 'continue'} else None
        result = (auto, correct)
        for label in ('all', row['language'], row['kind'], f"{row['kind']}/{row['language']}",
                      f"split/{row['split']}", f"split/{row['split']}/{row['language']}"):
            slices[label].append(result)
    report = {}
    for label, scored in slices.items():
        report[label] = {'all_correct': rate(sum(ok for _, ok in scored), len(scored)),
                         'retrospective_98': curve(scored)}
        if threshold is not None:
            accepted = [correct for score, correct in scored if score is not None and score >= threshold]
            report[label]['fixed_threshold'] = {'threshold': threshold,
                                                'accuracy': rate(sum(accepted), len(accepted)),
                                                'coverage': rate(len(accepted), len(scored))}
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--gold', required=True)
    parser.add_argument('--predictions', required=True)
    parser.add_argument('--threshold', type=float)
    args = parser.parse_args()
    try:
        report = evaluate(read_jsonl(args.gold), read_jsonl(args.predictions), threshold=args.threshold)
    except (ValueError, OSError) as exc:
        print(exc, file=sys.stderr)
        return 2
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
