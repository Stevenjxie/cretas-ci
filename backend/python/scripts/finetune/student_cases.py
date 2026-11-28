"""Offline program-derived targets for TS-DATA-GEN."""
from __future__ import annotations

import hashlib
import json
import random
import subprocess
import sys
from collections import defaultdict
from dataclasses import asdict
from datetime import date, timedelta
from decimal import Decimal
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
BACKEND = ROOT / 'backend/python'
EXECUTOR_CONTRACT = 'main/Plan-v1'
sys.path.insert(0, str(ROOT / 'scripts/finetune'))
sys.path.insert(0, str(BACKEND))
sys.path.insert(0, str(BACKEND / 'smartbi'))

from ctx_student import serialize_candidates  # noqa: E402
from distill_common import build_intent_table  # noqa: E402


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False,
                                     separators=(',', ':')).encode()).hexdigest()


def git_at(root, *args):
    return subprocess.check_output(['git', '-C', str(root), *args], text=True, encoding='utf-8').strip()


def bind_executor(checkout):
    """Use the checked-out main Plan v1 executor, including in legacy controls."""
    from smartbi.services.upload_ask import executor

    expected = checkout.resolve() / 'backend/python/smartbi/services/upload_ask/executor.py'
    if Path(executor.__file__).resolve() != expected:
        raise ValueError('Imported Plan executor is outside the requested checkout')
    return executor


HEADERS = (
    ('日期', '车间', '产品', '产量', '单位', '生产记录 ID'),
    ('Date', 'Workshop', 'Product', 'Output', 'Unit', 'Production record ID'),
    ('Data', 'Reparto', 'Prodotto', 'Produzione', 'Unità', 'ID registro produzione'),
)
SCHEMAS = ('scalar', 'dated', 'nested', 'shift', 'period_pivot')


def upload_source(rng, number, schema, language):
    day, area, item, measure, unit_col, record = HEADERS[('zh', 'en', 'it').index(language)]
    unit = rng.choice(('kg', 'g', 't', 'pcs', '箱'))
    measure = f'{measure} ({unit})'
    if schema in {'shift', 'period_pivot'}:
        area, item = {'shift': ('班组', '配方'), 'period_pivot': ('Linea', 'Famiglia')}[schema]
    columns = [area, item, measure, unit_col, record]
    extra = {'shift': '库区', 'period_pivot': 'Turno'}.get(schema)
    if extra:
        columns += [extra, '用量 (min)']
    if schema != 'scalar':
        columns.insert(0, day)
    start = date(2023 + number % 4, rng.randrange(1, 13), rng.randrange(1, 24))
    areas = [f'{rng.choice(("A", "B", "C", "D"))}-{rng.randrange(100, 999)}' for _ in range(2)]
    if len(set(areas)) != len(areas):
        areas[1] += 'B'
    items = [f'{prefix}-{rng.randrange(101, 999)}' for prefix in ('P', 'Q', 'R')]
    details = []
    for idx in range(rng.randrange(7, 12)):
        row = {area: areas[idx % 2], item: items[idx % 3], record: f'REC-{idx + 1:03d}',
               measure: None if idx == 3 else rng.randrange(5, 95), unit_col: unit}
        if day in columns:
            row[day] = (start + timedelta(days=idx * rng.choice((1, 3, 7)))).isoformat()
        if extra:
            row.update({extra: f'S-{idx % 3 + 1}', '用量 (min)': rng.randrange(10, 90)})
        details.append(row)
    summary = {**details[0], area: rng.choice(('小计', 'Subtotal', 'Subtotale')), record: None,
               measure: sum(r[measure] or 0 for r in details)}
    rng.shuffle(columns)
    metadata = [{"original_name": area, "is_group_key": True, "is_dimension": True,
                 "subtotal_labels": ["小计", "Subtotal", "Subtotale"]},
                {"original_name": item, "is_group_key": True, "is_dimension": True}]
    if extra:
        metadata.append({'original_name': extra, 'is_group_key': True, 'is_dimension': True})
    if day in columns:
        metadata.append({'original_name': day, 'is_time': True})
    return columns, metadata, details, summary, (day, area, item, measure, unit, record)


def independent_total(details, semantic, day, unit):
    """Recompute from detail values prior to injecting subtotal rows."""
    grouped = defaultdict(list)
    for row in details:
        if 'filter' in semantic and row[semantic['filter']['column']] != semantic['filter']['value']:
            continue
        key = tuple(row[column] for column in semantic.get('groups', []))
        grain = semantic.get('grain')
        if grain:
            stamp = date.fromisoformat(row[day])
            if grain == 'week':
                stamp -= timedelta(days=stamp.weekday())
            key += (stamp.isoformat()[:7] if grain == 'month' else stamp.isoformat(),)
        grouped[key].append(row[semantic['measure']])
    cells = []
    agg = semantic['agg']
    for key, values in sorted(grouped.items()):
        present = [value for value in values if value is not None]
        if agg == 'count':
            value = len(present)
        else:
            present = list(map(Decimal, present))
            value = {'sum': sum, 'min': min, 'max': max,
                     'mean': lambda nums: sum(nums) / len(nums)}[agg](present) if present else None
        cells.append([list(key), decimal_text(value)])
    return {'rows': cells, 'unit': '' if agg == 'count' else unit,
            'matched_rows': sum(map(len, grouped.values()))}


def to_plan(executor, semantic):
    from smartbi.services.upload_ask.entity_scan import Entity

    payload = {'measures': [{'id': 'm1', 'col': semantic['measure'], 'agg': semantic['agg']}]}
    groups = [{'col': col} for col in semantic.get('groups', [])]
    if 'grain' in semantic:
        groups.append({'grain': semantic['grain']})
    if groups:
        payload.update(kind='grouped', group_by=groups)
    entities = []
    if match := semantic.get('filter'):
        col, value = match['column'], match['value']
        entities.append(Entity('e1', 'value', 0, len(value), value, value, ((col, value),)))
        payload['filters'] = [{'col': col, 'op': 'eq', 'ent': ['e1']}]
    return executor.Plan.model_validate(payload), entities


def actual_total(executor, frame, card, plan, entities):
    result = executor.execute(frame, card, plan, entities)
    return {'rows': [[list(r.keys), decimal_text(r.cells[0].value)]
                     for r in result.rows], 'unit': result.units[0], 'matched_rows': result.matched_rows}


def decimal_text(value):
    return None if value is None else format(Decimal(value).normalize(), 'f')


def upload_case(executor, rng, number, split, difficulty, language):
    shapes = SCHEMAS[-2:] if split == 'structure' else SCHEMAS[:3]
    schema = rng.choice(shapes[1:] if difficulty == 'contrast' and split != 'structure' else shapes)
    cols, meta, details, subtotal, fields = upload_source(rng, number, schema, language)
    day, area, item, measure, unit, record = fields
    data = details + [subtotal]
    rng.shuffle(data)
    frame = executor.pd.DataFrame(data, columns=cols)
    from smartbi.services.upload_ask.schema_card import build_card

    card = build_card(frame, meta, version='synthetic-v1', grain=schema)
    op = ('count' if split == 'capability' and difficulty not in {'clarify', 'refuse'} else
          rng.choice(('sum', 'mean', 'max', 'min', 'count') if difficulty not in {'clarify', 'refuse'} and split == 'train'
                     else ('sum', 'mean', 'max', 'min')))
    semantic = {'action': 'execute', 'measure': record if op == 'count' else measure, 'agg': op}
    if schema in {'nested', 'shift'}:
        semantic['groups'] = [rng.choice((area, item))]
    elif schema == 'period_pivot':
        semantic.update(groups=[area], grain=rng.choice(('week', 'month')))
    elif schema == 'dated' and rng.random() < .6:
        semantic['grain'] = rng.choice(('day', 'week', 'month'))
    if difficulty == 'contrast':
        semantic['grain'] = rng.choice(('day', 'week', 'month'))
    # Equality parameters create independently testable, closely related alternatives.
    filter_columns = [field for field in (area, item) if field not in semantic.get('groups', [])]
    filter_column = rng.choice(filter_columns)
    semantic['filter'] = {'column': filter_column, 'value': rng.choice(details)[filter_column]}
    plan, entities = to_plan(executor, semantic)
    expected = independent_total(details, semantic, day, unit)
    actual = actual_total(executor, frame, card, plan, entities)
    if actual != expected:
        raise ValueError(f'Executor/oracle discrepancy for generated case {number}: {actual!r} != {expected!r}')
    truth = {'plan': plan.model_dump(mode='json', exclude_defaults=True),
             'entities': [asdict(e) for e in entities], 'result': actual}
    if difficulty == 'clarify':
        # A request omitting the selected aggregate has multiple valid interpretations.
        semantic = {k: v for k, v in semantic.items() if k != 'agg'}
        semantic.update(action='clarify', missing='agg')
        truth = None
    elif difficulty == 'refuse':
        missing = rng.choice(('OEE', 'MTBF', 'MTTR', 'FPY'))
        semantic.update(action='refuse', measure=missing, missing='column')
        invalid, entities = to_plan(executor, semantic)
        try:
            executor.execute(frame, card, invalid, entities)
        except executor.PlanError as exc:
            if exc.code != 'unknown_column':
                raise
            truth = {'error': exc.code}
        else:
            raise ValueError('Missing column unexpectedly executed')
    elif difficulty == 'contrast':
        alternative = {'day': 'week', 'week': 'month', 'month': 'week'}[semantic['grain']]
        wrong, entities = to_plan(executor, dict(semantic, grain=alternative))
        truth['rejected_plan'] = wrong.model_dump(mode='json', exclude_defaults=True)
        truth['rejected_result'] = actual_total(executor, frame, card, wrong, entities)
    # A writer gets the user's intent and observable details, never the gold disposition.
    scene = {'role': rng.choice(('shift lead', 'workshop clerk', 'production planner')),
             'view': 'production spreadsheet', 'object': semantic['measure'],
             'goal': {'sum': 'physical amount produced in total', 'mean': 'average output per record',
                      'min': 'lowest recorded output', 'max': 'highest recorded output',
                      'count': 'number of production records, one per populated record ID',
                      None: 'take a look at the production figures'}[semantic.get('agg')],
             'filter': semantic['filter'], 'groups': semantic.get('groups', []), 'period': semantic.get('grain')}
    capability = ('clarify_aggregation' if difficulty == 'clarify' else
                  'refuse_missing_column' if difficulty == 'refuse' else f'aggregate_{op}')
    return {'id': f'upload-{number:06d}', 'kind': 'upload', 'split': split,
            'language': language, 'difficulty': difficulty,
            'family': semantic.get('agg', 'ambiguous'), 'scenario': scene,
            'schema_family': schema, 'target': semantic,
            'input': {'columns': [{'name': c.name, 'role': c.role, 'unit': c.unit,
                                   **({'entity': 'record'} if c.name == record else {'values': c.values})}
                                  for c in card.columns], 'grain': schema},
            'evidence': {'capability': capability, 'columns': cols, 'metadata': meta, 'rows': data, 'truth': truth}}


# Short business concepts, assembled into scenario cards. No catalog prose is sent to the writer.
DECISION_SCENES = {
    'MATERIAL_BATCH_QUERY': ('warehouse clerk', 'batch list', 'raw material lots and quantities'),
    'MATERIAL_BATCH_WIP_QUERY': ('warehouse clerk', 'batch list', 'work-in-progress lots'),
    'MATERIAL_EXPIRED_QUERY': ('warehouse clerk', 'shelf life', 'lots past their expiry date'),
    'MATERIAL_EXPIRING_ALERT': ('warehouse clerk', 'shelf life', 'lots nearing their expiry date'),
    'MATERIAL_TODAY_RECEIVING_QUERY': ('receiving clerk', 'receiving', 'deliveries still waiting to be received today'),
    'QUALITY_DEFECT_QUERY': ('quality inspector', 'inspection', 'defects observed during inspections'),
    'QUALITY_RETURN_QUERY': ('quality inspector', 'inspection', 'inspection return slips'),
    'QUALITY_CHECK_SUMMARY': ('quality lead', 'inspection', 'overview of inspection results'),
    'QUALITY_CHECK_QUERY': ('quality inspector', 'inspection', 'items to inspect'),
    'CUSTOMER_LIST': ('sales clerk', 'customers', 'customer directory'),
    'CUSTOMER_BY_TYPE': ('sales clerk', 'customers', 'customers in one customer category'),
    'CUSTOMER_PURCHASE_HISTORY': ('sales clerk', 'customers', 'a customer’s past purchases'),
    'SHIPMENT_QUERY': ('dispatch clerk', 'dispatch', 'individual shipments'),
    'SHIPMENT_STATS': ('dispatch lead', 'dispatch', 'shipment totals and aggregate statistics'),
    'PRODUCTION_PROGRESS_DASHBOARD': ('shift lead', 'production', 'how far production has progressed'),
    'PRODUCTION_DEMAND_QUERY': ('production planner', 'production', 'orders with a production shortage'),
}
REQUIRED_SLOT = {'CUSTOMER_BY_TYPE': 'customer_type', 'CUSTOMER_PURCHASE_HISTORY': 'customer',
                 'MATERIAL_BATCH_QUERY': 'site', 'SHIPMENT_STATS': 'date_range'}
PAGINATED = {'MATERIAL_BATCH_QUERY', 'MATERIAL_BATCH_WIP_QUERY', 'MATERIAL_EXPIRED_QUERY',
             'QUALITY_DEFECT_QUERY', 'QUALITY_RETURN_QUERY', 'CUSTOMER_LIST', 'SHIPMENT_QUERY'}


class DecisionCases:
    def __init__(self):
        from ai.db import filter_intents_for_request
        from ai.factory_catalog import get_catalog

        self.table = build_intent_table()
        catalog = get_catalog()
        self.rows = {r['intent_code']: r for r in filter_intents_for_request(
            list(catalog['canonical'].values()), 'F006', 'FACTORY') if r['intent_code'] in self.table}
        self.read = sorted(c for c in self.rows if self.table[c]['read_only'])
        self.write = sorted(set(self.rows) - set(self.read))
        families = {self.table[c]['family'] for c in self.read if c in DECISION_SCENES}
        self.held = {'CUSTOMER'} & families
        self.revision = digest(catalog['canonical'])

    def make(self, rng, number, split, difficulty, language, *, write=False):
        from ai.db import filter_rows_by_rw_mode

        available = [c for c in self.read if c in DECISION_SCENES and
                     (self.table[c]['family'] in self.held) == (split == 'capability')]
        eligible = available
        if difficulty == 'continue':
            eligible = [c for c in available if c in PAGINATED]
        elif difficulty == 'clarify':
            eligible = [c for c in available if c in REQUIRED_SLOT]
        elif difficulty == 'contrast':
            eligible = [c for c in available if sum(self.table[a]['family'] == self.table[c]['family'] for a in available) > 1]
        target_code = rng.choice(self.write if write else eligible)
        perm = {f"{self.table[c]['family'].lower()}:{'read' if c in self.read else 'write'}"
                for c in available if rng.random() < .6}
        perm_key = self.table[target_code]['family'].lower() + (':write' if write else ':read')
        if difficulty == 'refuse':
            perm.discard(perm_key)
        else:
            perm.add(perm_key)
        alternatives = [c for c in available if c != target_code]
        comparable = [c for c in alternatives if self.table[c]['family'] == self.table[target_code]['family']]
        close = rng.choice(comparable) if comparable else rng.choice(alternatives)
        distractors = [c for c in alternatives if c != close]
        candidates = [target_code, close] + rng.sample(distractors, min(8, len(distractors)))
        rows = [dict(self.rows[c], required_permission=self.table[c]['family'].lower() +
                     (':read' if c in self.read else ':write')) for c in candidates]
        visible = [r['intent_code'] for r in filter_rows_by_rw_mode(rows, 'OPERATE' if write else 'READ', perm)
                   if r['required_permission'] in perm][:7]
        if (target_code in visible) != (difficulty != 'refuse'):
            raise ValueError('Catalog filter disagrees with the synthetic permission fixture')
        rng.shuffle(visible)
        ids = dict(zip(visible, [f'o{value:04x}' for value in rng.sample(range(65536), len(visible))]))
        action = ('propose' if write else {'clarify': 'clarify', 'refuse': 'refuse',
                  'continue': 'continue'}.get(difficulty, 'select'))
        state = {}
        missing = None
        if action == 'continue':
            state = {'previous': ids[target_code], 'page': rng.randrange(1, 12), 'pending': 'page'}
        elif action == 'clarify':
            missing = REQUIRED_SLOT[target_code]
            state = {'previous': ids[target_code], 'required_fields': [missing], 'confirmed': {}}
        if difficulty == 'refuse':
            action = 'refuse'
        options = [{'id': ids[c], 'name': self.table[c]['name'], 'description': self.table[c]['description'],
                    'mode': self.table[c]['access_mode']} for c in visible]
        expected = {'action': action, 'option': ids.get(target_code) if action not in {'refuse', 'clarify'} else None}
        if action == 'continue':
            expected['page'] = state['page'] + 1
        if missing:
            expected['missing'] = missing
        target = self.table[target_code]
        role, view, goal = DECISION_SCENES.get(target_code, ('shift lead', 'work queue', target['name']))
        scenario = {'role': role, 'view': view, 'goal': goal}
        if action == 'continue':
            scenario = {'role': role, 'view': 'open results page', 'goal': 'next page of the current results'}
        elif action == 'propose':
            scenario['goal'] = {'draft_for_confirmation': goal}
        else:
            scenario['occasion'] = rng.choice(('shift handover', 'mid-shift check', 'preparing a team update',
                                               'quick check while on the floor', 'checking after a call'))
        return {'id': f'{"write" if write else "decision"}-{number:06d}', 'kind': 'write' if write else 'decision',
                'split': split, 'language': language, 'difficulty': difficulty, 'family': target['family'],
                'input': {'options': options, 'state': state, 'mode': 'proposal_only' if write else 'read_only',
                          'serialized_options': serialize_candidates({'candidates': visible}, self.table, 180)},
                'target': expected, 'scenario': scenario,
                'evidence': {'capability': target_code, 'catalog': self.revision, 'permission_fixture': 'synthetic_scope',
                             'permissions': sorted(perm), 'option_capabilities': ids, 'source_description': target['description'],
                             **({'near_capability': close} if difficulty == 'contrast' and close in visible else {})}}


def seed(number, namespace):
    return random.Random(f'TS-DATA-GEN-v2/{namespace}/{number}')
