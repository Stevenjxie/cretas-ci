"""Read-only daily log aggregation. Dates use the timestamps in the supplied logs.

Usage: python daily_ai_metrics.py --date YYYY-MM-DD --write-intents codes.csv log [...]
CSV must contain an intent_code column listing WRITE intents; no database access.
Rates report numerator and denominator so incomplete coverage is visible.
"""
import argparse
import csv
import json
import math
import re
from collections import Counter
from datetime import date
from pathlib import Path

NM = "NOT_MEASURED"
FIELDS = re.compile(r"\b([a-z0-9_]+)=(\[[^]]*\]|\S+)")


def pct(n, d):
    return {"numerator": n, "denominator": d, "rate": round(n / d, 4)} if d else NM


def percentile(values, p):
    values = sorted(values)
    return values[max(0, math.ceil(p * len(values)) - 1)]


def aggregate(lines, day, write_set=None):
    decisions, kb, outcomes, attempts = [], [], Counter(), []
    cannot = 0
    event_instrumented = False
    for line in lines:
        if day not in line[:40]:
            continue
        if 'intent_decision_result ' in line:
            fields = dict(FIELDS.findall(line.split('intent_decision_result ', 1)[1]))
            decisions.append(fields)
            event_instrumented |= 'query_len' in fields
        if 'ai_cannot_confirm reason=' in line:
            cannot += 1
            event_instrumented = True
        if 'intent_kb_on_abstain ' in line:
            match = re.search(r'\boutcome=([\w-]+)', line)
            if match:
                outcomes[match.group(1)] += 1
        if 'kb_answer_result ' in line:
            try:
                kb.append(json.loads(line.split('kb_answer_result ', 1)[1]))
            except (ValueError, TypeError):
                pass
        m = re.search(r'slot=extraction OK via ([^/\s]+)/([^\s]+)(.*)', line, re.I)
        if m:
            elapsed = re.search(r'\belapsed_ms=(\d+)', m[3])
            attempts.append((m[1] + '/' + m[2], int(elapsed[1]) if elapsed else None))

    def distribution(field):
        values = [d[field] for d in decisions if d.get(field) not in (None, '-')]
        return dict(Counter(values)) if values else NM

    candidates = [c for d in decisions if d.get('final') == 'CLARIFY_CANDIDATES'
                  for c in d.get('returned_cands', '[]').strip('[]').split(',') if c and c != '-']
    short = [d for d in decisions if d.get('query_len', '').isdigit() and int(d['query_len']) <= 6
             and d.get('model_abstained') in ('0', '1')]
    cited = [k for k in kb if isinstance(k.get('citations'), int) and k.get('outcome') == 'grounded']
    # This observable cohort is the fallback model's explicit EXECUTE choice;
    # purpose=WRITE_REQUEST alone also includes read-only routing and is not a write-intent denominator.
    writes = [d for d in decisions if d.get('fallback', '').startswith('EXECUTE/')
              and write_set is not None and d['fallback'].split('/', 1)[1] in write_set and d.get('final')]
    timings = [ms for model, ms in attempts if '27b' in model.lower() and ms is not None]
    return {
        '1_decision': {'f2_prime': distribution('f2_prime'), 'purpose_parse': distribution('purpose_parse'),
                       'clarification_write_candidates': pct(sum(c in write_set for c in candidates), len(candidates)) if write_set is not None else NM},
        '2_short_abstention': pct(sum(d['model_abstained'] == '1' for d in short), len(short)),
        '3_kb': {'outcome': dict(outcomes) if outcomes else NM,
                 'grounded_with_citations': pct(sum(k['citations'] > 0 for k in cited), len(cited))},
        '4_unresolved_broadens': NM,
        '5_write_clarification': {'cohort': 'fallback_EXECUTE_write', 'rate': pct(sum(d['final'].startswith('CLARIFY') for d in writes), len(writes)),
                                  'ai_cannot_confirm': cannot if event_instrumented else NM},
        '6_extraction': {'models': dict(Counter(model for model, _ in attempts)) if attempts else NM,
                         '27b_elapsed_ms': {'samples': len(timings), 'p50': percentile(timings, .5), 'p95': percentile(timings, .95)} if timings else NM},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--date', required=True, type=date.fromisoformat)
    parser.add_argument('--write-intents', type=Path, help='CSV with intent_code column (WRITE codes only)')
    parser.add_argument('logs', nargs='+', type=Path)
    args = parser.parse_args()
    write_set = None
    if args.write_intents:
        with args.write_intents.open(encoding='utf-8-sig', newline='') as f:
            reader = csv.DictReader(f)
            if not reader.fieldnames or 'intent_code' not in reader.fieldnames:
                parser.error('write-intents CSV needs intent_code column')
            has_mode = 'mode' in reader.fieldnames
            write_set = {row['intent_code'].strip() for row in reader if row['intent_code'].strip()
                         and (not has_mode or row.get('mode', '').strip().upper() == 'WRITE')}
    def lines():
        for path in args.logs:
            with path.open(encoding='utf-8', errors='replace') as f:
                yield from f
    result = aggregate(lines(), args.date.isoformat(), write_set)
    output = json.dumps(result, ensure_ascii=False, indent=2)
    print(output)
    return 2 if NM in output else 0


if __name__ == '__main__':
    raise SystemExit(main())
