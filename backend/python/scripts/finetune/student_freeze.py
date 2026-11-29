"""Generate, back-translate and freeze synthetic student data outside the repository."""
from __future__ import annotations

import json
import re
import random
import subprocess
import time
from collections import Counter
from difflib import SequenceMatcher
from pathlib import Path

from student_cases import DecisionCases, EXECUTOR_CONTRACT, ROOT, bind_executor, digest, git_at, seed, upload_case
from student_eval import same_outcome

from distill_common import read_jsonl, sha256_file, write_jsonl
from distill_leak_check import ProtectedIndex, SEALED_FINGERPRINTS, fingerprint, load_sealed_hashes

LANGUAGES = {'zh': 'Mandarin Chinese', 'en': 'English', 'it': 'Italian'}
SHARES = {'zh': 80, 'en': 10, 'it': 10}
STYLES = ('spoken on shift', 'brief internal chat', 'shorthand', 'rushed with minor typos', 'ordinary polite request')
HELD_STYLES = ('elliptic with omitted subject', 'colloquial with an afterthought', 'indirect with a correction')
DIFFICULTIES = ('ordinary',) * 10 + ('continue',) * 4 + ('clarify',) * 2 + ('refuse',) * 2 + ('contrast',) * 2
MODELS = {'qwen3.5:9b': ('d63f830f28d5',),
          'qwen3.5:27b': ('2d2e4b8fc7c0', '41eb9db48b39', '64ae5b1d651f')}
AUTH = {'origin': 'synthetic_no_customer_inputs', 'authorization': 'TS-DATA-GEN',
        'customer_data': False, 'training_use': False}
PROTECTED = {
    'sealed_decision': SEALED_FINGERPRINTS,
    'sealed_decision_v2': SEALED_FINGERPRINTS.parents[2] / 'Cretas意图独立验收-v2-20261112/sealed/fingerprints.jsonl',
    'sealed_decision_v3': None,
    'bench_upload_ask': None,
    's0b_frozen60': None,
}
AUTHOR = 'qwen3.5:9b'
JUDGES = ('qwen3.5:27b', 'qwen3.5:9b')
HARD = {'clarify', 'refuse', 'contrast'}
CONTROL_FILE = ROOT / 'backend/python/tests/fixtures/student_data_review_controls.json'


def json_file(path, obj):
    payload = json.dumps(obj, indent=2, ensure_ascii=False) + '\n'
    pending = path.with_suffix(path.suffix + '.pending')
    pending.write_text(payload, encoding='utf-8')
    pending.replace(path)


def atomic_jsonl(path, rows):
    pending = path.with_suffix(path.suffix + '.pending')
    write_jsonl(pending, rows)
    pending.replace(path)


def schedule(n):
    if n % 10:
        raise ValueError('Batch sizes must be multiples of 10')
    return [language for language, share in SHARES.items() for _ in range(n * share // 100)]


class Source:
    def __init__(self, r12):
        self.executor = bind_executor(r12)
        self.decisions = DecisionCases()
        self.counts = Counter()

    def row(self, kind, split, language, difficulty):
        self.counts[kind] += 1
        number = self.counts[kind]
        rng = seed(number, kind)
        style = rng.choice(HELD_STYLES if split == 'expression' else STYLES)
        if kind == 'upload':
            row = upload_case(self.executor, rng, number, split, difficulty, language)
        else:
            row = self.decisions.make(rng, number, split, difficulty, language, write=kind == 'write')
        row['style'] = style
        row['provenance'] = dict(AUTH)
        return row


def quota(size, kind):
    counts = Counter(schedule(size))
    hard_counts = {lang: n // 4 if kind != 'write' else 0 for lang, n in counts.items()}
    deficit = (size + 3) // 4 - sum(hard_counts.values()) if kind != 'write' else 0
    for lang in sorted(counts, key=lambda lang: counts[lang] % 4, reverse=True)[:deficit]:
        hard_counts[lang] += 1
    return {(lang, hard): hard_counts[lang] if hard else n - hard_counts[lang]
            for lang, n in counts.items() for hard in (True, False)}


def passes_quota(counts, size, kind):
    languages = Counter(row['language'] for row in counts)
    difficult = sum(row['difficulty'] in HARD for row in counts)
    return languages == Counter(schedule(size)) and (kind == 'write' or difficult * 4 >= size)


class Ollama:
    """Loopback-only inference on the SSH host, using installed Apache-licensed models."""
    def __init__(self, host):
        self.ssh = ['ssh', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=8', host]
        self.provenance = {}

    def run(self, cmd, payload=None, timeout=360):
        proc = subprocess.run(self.ssh + [cmd], input=payload, capture_output=True,
                              timeout=timeout, encoding='utf-8', errors='replace')
        if proc.returncode:
            raise RuntimeError(f'SSH command exit {proc.returncode}: {proc.stderr.strip()}')
        return proc.stdout

    def api(self, endpoint, payload=None):
        cmd = f'curl --silent --show-error --fail --max-time 330 http://127.0.0.1:11434/api/{endpoint}'
        if payload is not None:
            cmd += " -H 'Content-Type: application/json' --data-binary @-"
        return json.loads(self.run(cmd, json.dumps(payload) if payload is not None else None))

    def verify(self, name):
        match = next((m for m in self.api('tags')['models'] if m['name'] == name), None)
        if not match or not match['digest'].startswith(MODELS[name]):
            raise ValueError(f'{name} expected digest {MODELS[name]} is unavailable')
        info = self.api('show', {'model': name})
        text = info.get('license', '')
        if not re.search(r'Apache License\s+Version 2\.0', text):
            raise ValueError(f'{name} Apache-2.0 license not verified on host')
        self.provenance[name] = {'digest': match['digest'], 'license': 'Apache-2.0',
                                 'license_text_digest': digest(text), 'details': match['details'],
                                 'ollama': self.api('version')['version'],
                                 'weights': f"https://huggingface.co/Qwen/Qwen3.5-{name.split(':')[1].upper()}"}

    def chat(self, model, instructions, items, *, temperature):
        cmd = ('if pgrep -f "[R]unner.Worker|[m]aven|[g]radle|[x]codebuild" >/dev/null; then exit 75; fi; '
               "nice -n 19 curl --silent --show-error --fail --max-time 330 "
               "http://127.0.0.1:11434/api/chat -H 'Content-Type: application/json' --data-binary @-")
        if model not in self.provenance:
            raise ValueError(f'{model} was not verified')
        by_id = {str(index): item for index, item in enumerate(items)}
        compact_items = [dict(item, id=index) for index, item in by_id.items()]
        blind = instructions == BACK_TRANSLATE
        output_format = verification_format(items[0]['task']) if blind else 'json'
        payload = {'model': model, 'stream': False, 'think': False, 'format': output_format, 'keep_alive': '60s',
                   'options': {'temperature': temperature, 'num_ctx': 16384 if blind else 8192,
                               'num_predict': 3500},
                   'messages': [{'role': 'system', 'content': instructions},
                                {'role': 'user', 'content': json.dumps(compact_items, ensure_ascii=False)}]}
        deadline = time.monotonic() + 1800
        while True:
            try:
                reply = json.loads(self.run(cmd, json.dumps(payload)))
                rows = json.loads(reply['message']['content'])['items']
                result = {str(entry['id']): entry for entry in rows}
                if len(result) != len(rows) or set(result) - set(by_id):
                    raise ValueError('Model supplied duplicate or unexpected item IDs')
                if blind:
                    return {by_id[i]['id']: decode_phrase(by_id[i], value) for i, value in result.items()}
                return {by_id[i]['id']: value for i, value in result.items()}
            except RuntimeError as exc:
                if not str(exc).startswith('SSH command exit 75:') or time.monotonic() >= deadline:
                    raise
                time.sleep(30)


REWRITE = '''Write only natural things the worker would actually type, from these independent scenario cards.
Return JSON {"items":[{"id":"input id","utterance":"the request"}]} in input order.
Use the requested language and register. Ask for the worker's business goal in a short message.
Express physical amount as a quantity in its unit and count records as records, never units produced.
Keep the literal filter code and identify what it refers to, such as a product or workshop.
Keep any requested period/group. If period/group is absent, never invent it.
If only looking at production figures, leave the calculation open without asking how to aggregate.
If a detail is unspecified, simply leave it out. Never announce omitted details or system limits.
If requesting the next page, write a relative follow-up referring to current results, with no new task.
Do not mention alternate calculations, hidden choices, metadata, tool capabilities or documentation.
Write like a person on shift, without quoting the scenario or returning any JSON inside the request.'''

BACK_TRANSLATE = '''Interpret each user's message independently using only its visible table or options and state.
Return {"items":[{"id":"input id","l":"zh/en/it/other","q":"clean","neg":"none","o":{...}}]}.
Set l from the actual phrasing, ignoring literal business labels. Diagnose quality q independently of the plan:
clean = ordinary factory user's request; disclosure = explicitly announces a missing input, asks the assistant
which unstated calculation/scope to choose, or claims access is missing or the system cannot execute;
artificial_contrast = adds a contrived negation of an alternative aggregate; manual = reads like documentation,
mentions an internal release/project or repeats tool implementation or scope; invalid = not an intact user request.
Ordinary first-person requests and use of business labels alone are clean. Always report q even if the plan is clear.
In neg independently record the operation explicitly ruled out by the user (sum, mean, min, max, count).
For example, if someone asks for a total but says to exclude minimum, neg is min, even when o.g is s.
Use neg=none only when no aggregation is negated. A filter that excludes particular rows is not an aggregation negation.
For task upload use o keys: a = e execute, c clarify if aggregation undetermined, r refuse absent field;
m = exact visible column name or exact missing field name; g = s sum, a mean, l min, h max, n count;
b = ordered list of exact grouping column names; t = d day, w week, m month; f = [exact column name, exact value];
z = actual missing slot (agg for c, column for r). For r preserve other requested slots.
Physical amount, output quantities and totals are sums. Count only explicitly requested records, batches
or days, never units produced; a count of records binds the record ID. An explicit total is not clarification.
Bind measures and filters by name and role; infer which column the user refers to from their wording.
Omit g if undetermined. Omit b, t, f if unrequested. Use z="none" for execute. Never assume an aggregation or filter.
Example of an execute plan with a lower value: {"a":"e","m":"Output (kg)","g":"l","f":["Line","A-120"],"z":"none"}.
Example with aggregation missing: {"a":"c","m":"Output (kg)","f":["Line","A-120"],"z":"agg"}.
For decision/write use o keys: a = s select, n continue, c clarify, r refuse, p propose;
i = exact visible option ID (omit for c/r); p = requested page for n; m = actual missing slot for c;
k = exact phrase from the utterance that refers to the current results or asks for a next page for n;
use k="" for every other decision action. Always include k.
Only a genuine follow-up uses n. For n, i MUST be state.previous and p MUST be the requested page (state.page + 1 for next page).
Include i even when the user names no option. A self-contained new request
does not continue a previous page even if for the same topic. Use c when the requested capability needs a
required field and neither the utterance nor confirmed context supplies it. Use r only when none of the visible
options meets the request. Never infer refusal from user commentary about the system.'''

UPLOAD_ACTS = {'e': 'execute', 'c': 'clarify', 'r': 'refuse'}
DECISION_ACTS = {'s': 'select', 'n': 'continue', 'c': 'clarify', 'r': 'refuse', 'p': 'propose'}
AGGREGATIONS = {'s': 'sum', 'a': 'mean', 'l': 'min', 'h': 'max', 'n': 'count'}
GRAINS = {'d': 'day', 'w': 'week', 'm': 'month'}
QUALITY = ('clean', 'disclosure', 'artificial_contrast', 'manual', 'invalid')
PAGE_CUES = {
    'zh': ('下一页', '继续', '接着', '往下', '翻页', '后面的', '再往后'),
    'en': ('next page', 'continue', 'show more', 'more results', 'keep going'),
    'it': ('pagina successiva', 'prossima pagina', 'continua', 'avanti', 'altri risultati'),
}


def verification_format(kind):
    def obj(properties, required):
        return {'type': 'object', 'properties': properties, 'required': required, 'additionalProperties': False}

    integer, string = {'type': 'integer'}, {'type': 'string'}
    if kind == 'upload':
        slots = obj({'a': {'enum': list(UPLOAD_ACTS)}, 'm': string,
                     'g': {'enum': list(AGGREGATIONS)}, 'b': {'type': 'array', 'items': string},
                     't': {'enum': list(GRAINS)},
                     'f': {'type': 'array', 'items': string, 'minItems': 2, 'maxItems': 2},
                     'z': {'enum': ['none', 'agg', 'column']}}, ['a', 'm', 'z'])
    else:
        slots = obj({'a': {'enum': list(DECISION_ACTS)}, 'i': string, 'p': integer, 'm': string, 'k': string}, ['a', 'k'])
    match = obj({'id': string, 'l': {'enum': [*LANGUAGES, 'other']}, 'q': {'enum': list(QUALITY)},
                 'neg': {'enum': ['none', *AGGREGATIONS.values()]}, 'o': slots}, ['id', 'l', 'q', 'neg', 'o'])
    return obj({'items': {'type': 'array', 'items': match}}, ['items'])


def decode_phrase(item, entry):
    """Expand verifier codes to the independently comparable semantic plan."""
    try:
        slots = entry['o']
        if item['task'] == 'upload':
            columns = {c['name'] for c in item['input']['columns']}

            def column(name):
                if name not in columns:
                    raise ValueError('Expected an exact visible column name')
                return name

            action = UPLOAD_ACTS[slots['a']]
            measure = slots['m'] if action == 'refuse' else column(slots['m'])
            outcome = {'action': action, 'measure': measure}
            if slots.get('g') is not None:
                outcome['agg'] = AGGREGATIONS[slots['g']]
            if slots.get('b'):
                if not isinstance(slots['b'], list):
                    return {}
                outcome['groups'] = [column(c) for c in slots['b']]
            if slots.get('t') is not None:
                outcome['grain'] = GRAINS[slots['t']]
            if slots.get('f') is not None:
                name, value = slots['f']
                outcome['filter'] = {'column': column(name), 'value': value}
            if slots['z'] != 'none':
                outcome['missing'] = slots['z']
            if set(slots) - {'a', 'm', 'g', 'b', 't', 'f', 'z'}:
                return {}
        else:
            action = DECISION_ACTS[slots['a']]
            outcome = {'action': action, 'option': slots.get('i')}
            if 'p' in slots:
                outcome['page'] = slots['p']
            if 'm' in slots:
                outcome['missing'] = slots['m']
            if set(slots) - {'a', 'i', 'p', 'm', 'k'}:
                return {}
        return {'language': entry['l'], 'quality': entry['q'], 'negated_aggregation': entry['neg'], 'outcome': outcome,
                'cue': slots.get('k') if item['task'] != 'upload' else None}
    except (KeyError, ValueError, TypeError):
        return {}


def rewrite_input(row):
    return {'id': row['id'], 'language': LANGUAGES[row['language']], 'register': row['style'],
            'task': row['kind'], 'scenario': row['scenario']}


def rewriting_prompt(pack):
    locale = pack[0]['language']
    directive = {'zh': '本批所有用户问句必须用中文。字段名称和编号可保留原文。',
                 'en': 'Write all requests in English. Preserve literal fields and codes.',
                 'it': 'Scrivi tutte le richieste in italiano. Conserva le etichette e i codici letterali.'}[locale]
    return REWRITE + '\n' + directive


def translate_input(row, utterance):
    if row['kind'] == 'upload':
        inputs = {'columns': [{key: column[key] for key in ('name', 'role', 'unit', 'entity') if key in column}
                              for column in row['input']['columns']]}
    else:
        inputs = {key: row['input'][key] for key in ('options', 'state', 'mode') if key in row['input']}
    return {'id': row['id'], 'utterance': utterance, 'task': row['kind'], 'input': inputs}


def text_gate(row, text):
    """Check structure without changing the user's wording."""
    if not isinstance(text, str) or not (4 <= len(text.strip()) <= 280) or not any(c.isalpha() for c in text):
        return 'malformed_utterance'
    if any(c in text for c in '{}\r\n`') or text.strip().endswith((',', '\\', '"', '”')):
        return 'serialization_residue'
    target = row['target']
    if row['kind'] == 'upload':
        if target.get('agg') == 'count':
            field = next((c for c in row['input']['columns'] if c['name'] == target['measure']), {})
            if field.get('entity') not in {'record', 'batch', 'day'} or field.get('unit'):
                return 'count_non_entity'
        if 'excluded_agg' in target:
            return 'contrived_gold'
        literal = target.get('filter', {}).get('value')
        if literal and literal not in text:
            return 'missing_filter_literal'
    if not plausible_script(row, text):
        return 'wrong_script'
    if target['action'] == 'continue' and not has_page_cue(text, row['language']):
        return 'missing_continuation_cue'
    description = row.get('evidence', {}).get('source_description', '')
    if description:
        message = copy_key(text)
        overlap = SequenceMatcher(None, message, copy_key(description), autojunk=False).find_longest_match().size
        if overlap >= 24 and overlap * 2 >= len(message):
            return 'catalog_copy'
    return None


def copy_key(text):
    return ''.join(c.casefold() for c in text if c.isalnum())


def has_page_cue(text, language):
    """A fresh business noun is not evidence for a relative result-page command."""
    if language == 'zh':
        return any(marker in text for marker in PAGE_CUES['zh'])
    words = ' '.join(re.findall(r'[^\W\d_]+', text.casefold()))
    return any(f' {marker} ' in f' {words} ' for marker in PAGE_CUES[language])


def evaluate_candidate(row, text, answers, hashes, seen, near):
    """One semantically matching blind result is a human-review candidate, never an acceptance."""
    if len(answers) != len(JUDGES):
        raise ValueError('Expected two independent blind responses')
    if reason := text_gate(row, text):
        return 'reject', reason
    if any(a.get('negated_aggregation') in AGGREGATIONS.values() for a in answers):
        return 'reject', 'negated_aggregation'
    bad = {a.get('quality') for a in answers} & (set(QUALITY) - {'clean'})
    if bad:
        return 'reject', 'quality_' + next(flag for flag in QUALITY if flag in bad)
    observed_languages = {a.get('language') for a in answers} & {*LANGUAGES, 'other'}
    if observed_languages and row['language'] not in observed_languages:
        return 'reject', 'language_mismatch'
    matches = 0
    for answer in answers:
        if (answer.get('quality') != 'clean' or answer.get('language') != row['language'] or
                answer.get('negated_aggregation') != 'none'):
            continue
        if not same_outcome(row['target'], answer.get('outcome')):
            continue
        if row['target']['action'] == 'continue':
            cue = answer.get('cue')
            if not isinstance(cue, str) or cue.strip() not in text or not has_page_cue(cue, row['language']):
                continue
        matches += 1
    if not matches:
        return 'reject', 'both_blind_mismatch'
    h = fingerprint(text)
    if any(h in values for values in hashes.values()):
        return 'reject', 'sealed_fingerprint'
    if h in seen:
        return 'reject', 'exact_duplicate'
    if near and near.check(text):
        return 'reject', 'near_another_split'
    return ('accept', 'both_blind_match') if matches == 2 else ('human', 'one_blind_match')


def judge_pack(model, pack, texts):
    """Each judge gets a fresh chat with the same visible inputs and no writer context or gold."""
    answers = {name: {} for name in JUDGES}
    items = [translate_input(row, texts[row['id']]) for row in pack if row['id'] in texts]
    for name in JUDGES:
        if not items:
            break
        try:
            answers[name] = model.chat(name, BACK_TRANSLATE, items, temperature=0)
        except (ValueError, KeyError, TypeError):
            # Malformed output cannot supply an agreeing vote.
            continue
    return answers


def validate_live_controls(model, out):
    fixtures = json.loads(CONTROL_FILE.read_text(encoding='utf-8'))
    results = {}
    for kind in ('upload', 'decision'):
        pack = [row for row in fixtures if row['kind'] == kind]
        texts = {row['id']: row['utterance'] for row in pack if not text_gate(row, row['utterance'])}
        predictions = judge_pack(model, pack, texts)
        for row in pack:
            votes = [predictions[name].get(row['id'], {}) for name in JUDGES]
            verdict, reason = evaluate_candidate(row, row['utterance'], votes, {}, set(), None)
            results[row['id']] = {'verdict': verdict, 'reason': reason, 'votes': votes,
                                  'expected': row['control'],
                                  'witnessed': control_witness(row['id'], reason, votes)}
    proof = {'fixture_sha256': sha256_file(CONTROL_FILE), 'models': model.provenance,
             'controls': results, 'pass': all(r['verdict'] == r['expected'] and r['witnessed']
                                              for r in results.values())}
    json_file(out / 'audit-a-h.json', proof)
    print('A–H live controls:', {k: (v['verdict'], v['reason']) for k, v in results.items()}, flush=True)
    return proof['pass']


def control_witness(case_id, reason, votes):
    structural = {'A': 'count_non_entity', 'D': 'missing_continuation_cue', 'F': 'wrong_script',
                  'G': 'serialization_residue', 'H': 'catalog_copy'}
    prefix = case_id.split('-', 1)[0]
    if prefix in structural:
        return reason == structural[prefix]
    accepted_reasons = {'B': {'both_blind_mismatch'}, 'C': {'quality_disclosure'},
                        'E': {'negated_aggregation', 'quality_artificial_contrast'}, 'good': {'both_blind_match'}}
    return reason in accepted_reasons[prefix] and all('outcome' in vote for vote in votes)


def utterance(row, reply):
    text = reply.get(row['id'], {}).get('utterance')
    return text.strip() if isinstance(text, str) else ''


def plausible_script(row, text):
    names = [c['name'] for c in row['input'].get('columns', [])]
    names += [option['name'] for option in row['input'].get('options', [])]
    for name in sorted(set(names), key=len, reverse=True):
        text = text.replace(name, '')
    ideographs = len(re.findall(r'[\u3400-\u9fff]', text))
    latin = sum(c.isalpha() and c.isascii() for c in text)
    return ideographs >= 2 if row['language'] == 'zh' else ideographs == 0 and latin >= 2


def make_case(source, kind, split, language, hard):
    rng = seed(source.counts[kind], f'{split}/{kind}/difficulty')
    difficulty = rng.choice(('clarify', 'refuse', 'contrast') if hard else
                            ('ordinary', 'ordinary', 'continue') if kind == 'decision' else ('ordinary',))
    return source.row(kind, split, language, difficulty)


def write_controls(source, out):
    for kind in ('upload', 'decision'):
        source.counts[kind] = 0
        rows = []
        segment = schedule(500)
        seed(500, kind).shuffle(segment)
        for language in segment:
            row = source.row(kind, 'train', language, DIFFICULTIES[len(rows) % len(DIFFICULTIES)])
            row['split'] = 'structured_control'
            rows.append(row)
        write_jsonl(out / f'control-{kind}-500.jsonl', rows)


def publish_stage(out, split, kind, size, rows):
    names = []
    if split in {'expression', 'structure', 'capability'}:
        # Hand the runner only inputs, and the scorer only gold. Keep evidence in the gold file.
        names = [f'{split}-{kind}-input-{size}.jsonl', f'{split}-{kind}-gold-{size}.jsonl']
        public = ('id', 'kind', 'split', 'language', 'input', 'utterance')
        private = ('id', 'kind', 'split', 'language', 'target', 'difficulty', 'family', 'evidence', 'fingerprints', 'provenance')
        inputs = [{k: r[k] for k in public} for r in rows]
        if kind == 'upload':
            for sample, row in zip(inputs, rows):
                table = {k: v for k, v in row['evidence'].items() if k in {'columns', 'metadata', 'rows'}}
                sample['input'] = dict(sample['input'], table=table)
        write_jsonl(out / names[0], inputs)
        write_jsonl(out / names[1], [{k: r[k] for k in private} for r in rows])
    else:
        names = [f'{split}-{kind}-{size}.jsonl']
        frozen = [dict(row, provenance=dict(row['provenance'], training_use=False,
                                           release_status='pending_organizer',
                                           training_scope='proposal_only' if kind == 'write' else kind))
                  for row in rows]
        write_jsonl(out / names[0], frozen)
    return {name: sha256_file(out / name) for name in names}


def protected_hashes(name, path):
    if name == 'sealed_decision_v2':
        # v2's MANIFEST records the same normalization but its registry uses `fp`.
        return {row['fp'] for row in read_jsonl(path)}
    return load_sealed_hashes(path)


def review_pack(rows, kind):
    rng = random.Random(f'TS-DATA-GEN-v2/organizer/{kind}')
    return rng.sample(rows, min(len(rows), 60))


def run_batch(source, model, out, batches, batch_size, budget):
    paths = {name: path for name, path in PROTECTED.items() if path and path.is_file()}
    hashes = {name: protected_hashes(name, path) for name, path in paths.items()}
    if any(not values or any(not re.fullmatch('[0-9a-f]{64}', h) for h in values) for values in hashes.values()):
        raise ValueError('Malformed or empty protected fingerprint input')
    protected = {name: {'result': 'available_exact_only', 'fingerprints': len(hashes[name]), 'sha256': sha256_file(path)}
                 if name in paths else {'result': 'not_compared_no_fingerprint_tool'}
                 for name, path in PROTECTED.items()}
    # Only previously generated synthetic samples are inspected here. Never open sealed inputs.
    quarantined = out.parent
    if (quarantined / 'training-quarantine.json').is_file():
        hashes['quarantined_synthetic_v1'] = {
            row['fingerprints']['utterance']
            for path in quarantined.glob('checkpoint-*.jsonl')
            for row in read_jsonl(path)
        }
        protected['quarantined_synthetic_v1'] = {'result': 'available_exact_only',
                                                 'fingerprints': len(hashes['quarantined_synthetic_v1'])}
    code_hashes = {p.name: sha256_file(p) for p in Path(__file__).parent.glob('student_*.py')}
    run_key = digest([code_hashes, EXECUTOR_CONTRACT, source.decisions.revision, model.provenance, batches, protected])
    state_path = out / 'run-state.json'
    state = (json.loads(state_path.read_text(encoding='utf-8')) if state_path.is_file() else
             {'run_key': run_key, 'accepted': {}, 'human': {}, 'stats': {}, 'files': {}, 'source_counts': {}})
    if state.get('run_key') != run_key:
        raise ValueError('Checkpoint belongs to a different run configuration')
    if not state_path.exists() and (out / 'manifest.json').exists():
        raise ValueError('Use a fresh repair directory; previous files are quarantined')
    for doc in state['files'].values():
        for name, expected in doc.items():
            if sha256_file(out / name) != expected:
                raise ValueError(f'Frozen artifact checksum mismatch: {name}')
    source.counts.update(state['source_counts'])
    seen = {r['fingerprints']['utterance'] for bucket in ('accepted', 'human')
            for group in state[bucket].values() for r in group}
    manifest = {'generator_source': {'head': git_at(ROOT, 'rev-parse', 'HEAD'), 'sha256': code_hashes},
                'executor': EXECUTOR_CONTRACT, 'capability_catalog': source.decisions.revision, 'models': model.provenance,
                'training_release': 'blocked_pending_organizer', 'authorization': AUTH, 'protected': protected,
                'real_corrections': 0, 'stages': {}, 'organizer_review': {}, 'target_language_mix': SHARES}

    def snapshot():
        state['source_counts'] = dict(source.counts)
        json_file(state_path, state)
        for split, kind, size in batches:
            key = f'{split}/{kind}/{size}'
            accepted = state['accepted'].get(key, [])
            human = state['human'].get(key, [])
            stage = state['stats'].get(key, {'attempted': 0, 'reasons': {}, 'by_capability': {}})
            stratified = {cap: dict(counts, yield_rate=counts.get('accept', 0) / counts['attempted'])
                          for cap, counts in sorted(stage['by_capability'].items())}
            manifest['stages'][key] = dict(
                stage, by_capability=stratified, total_accepted=len(accepted), human_review=len(human),
                target=size, complete=key in state['files'], files=state['files'].get(key, {}),
                languages=dict(Counter(r['language'] for r in accepted)),
                difficulties=dict(Counter(r['difficulty'] for r in accepted)),
                yield_rate=len(accepted) / stage['attempted'] if stage['attempted'] else None,
            )
            selection = review_pack(accepted, kind)
            name = f'organizer-review-{kind}.jsonl'
            atomic_jsonl(out / name, selection)
            manifest['organizer_review'][kind] = {'rows': len(selection), 'target': 60, 'file': name,
                                                  'sha256': sha256_file(out / name)}
        compared = sum(stage['reasons'].get(reason, 0) for stage in state['stats'].values()
                       for reason in ('both_blind_match', 'one_blind_match', 'sealed_fingerprint',
                                      'exact_duplicate', 'near_another_split'))
        for name in hashes:
            protected[name]['compared'] = compared
        json_file(out / 'manifest.json', manifest)

    deadline = time.monotonic() + budget
    snapshot()
    # Alternate work on the two tasks so neither can consume the entire available inference window.
    while time.monotonic() < deadline:
        attempted_this_round = False
        for split, kind, size in batches:
            if time.monotonic() >= deadline:
                break
            key = f'{split}/{kind}/{size}'
            accepted = state['accepted'].setdefault(key, [])
            human = state['human'].setdefault(key, [])
            stage = state['stats'].setdefault(key, {'attempted': 0, 'reasons': {}, 'by_capability': {}})
            if key in state['files'] or stage['attempted'] >= size * 6:
                continue
            remaining = Counter(quota(size, kind))
            for row in accepted:
                remaining[(row['language'], row['difficulty'] in HARD)] -= 1
            slots = list(remaining.elements())
            seed(stage['attempted'], key).shuffle(slots)
            if not slots:
                continue
            locale = slots[0][0]
            pack = [make_case(source, kind, split, language, hard)
                    for language, hard in [slot for slot in slots if slot[0] == locale][:batch_size]]
            attempted_this_round = True
            try:
                reply = model.chat(AUTHOR, rewriting_prompt(pack), [rewrite_input(r) for r in pack],
                                   temperature=.65)
            except (ValueError, TypeError, KeyError):
                reply = {}
            texts = {r['id']: text for r in pack if (text := utterance(r, reply)) and not text_gate(r, text)}
            verdicts = judge_pack(model, pack, texts)
            near_rows = [r['utterance'] for other, group in state['accepted'].items()
                         if not other.startswith(split + '/') for r in group]
            near = ProtectedIndex(near_rows) if near_rows else None
            for row in pack:
                cap = row['evidence'].get('capability', row['family'])
                counts = stage['by_capability'].setdefault(cap, {})
                stage['attempted'] += 1
                counts['attempted'] = counts.get('attempted', 0) + 1
                phrase = utterance(row, reply)
                votes = {name: verdicts[name].get(row['id'], {}) for name in JUDGES}
                disposition, reason = evaluate_candidate(row, phrase, list(votes.values()), hashes, seen, near)
                counts[disposition] = counts.get(disposition, 0) + 1
                stage['reasons'][reason] = stage['reasons'].get(reason, 0) + 1
                if disposition == 'reject':
                    continue
                h = fingerprint(phrase)
                seen.add(h)
                row.update(utterance=phrase, judgments=votes, review_status=reason)
                row['fingerprints'] = {'utterance': h, 'context_target': digest([row['input'], row['target']])}
                row['provenance'].update(rewrite_model=AUTHOR, blind_models=list(JUDGES))
                row.pop('scenario', None)
                (accepted if disposition == 'accept' else human).append(row)
            atomic_jsonl(out / f'checkpoint-{split}-{kind}.jsonl', accepted)
            atomic_jsonl(out / f'human-review-{kind}.jsonl', human)
            if len(accepted) == size and passes_quota(accepted, size, kind):
                state['files'][key] = publish_stage(out, split, kind, size, accepted)
            snapshot()
            print(key, 'attempted', stage['attempted'], 'accepted', len(accepted), 'human', len(human), flush=True)
        if not attempted_this_round:
            break
    write_jsonl(out / 'real-corrections.jsonl', [])
    return all(f'{s}/{k}/{n}' in state['files'] for s, k, n in batches)


if __name__ == '__main__':
    from student_r2 import main

    raise SystemExit(main())
