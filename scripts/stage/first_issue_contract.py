r"""Local stage HTTP/PG contract. Run under Global\CretasLocalStage with the
stage bootstrap password in PGPASSWORD and the F006 login in STAGE_PASS.
Arguments are the fresh production batch ID and its available packaging lot ID.
"""
import os
import sys
import time
from contextlib import contextmanager
from decimal import Decimal

import psycopg2
from psycopg2 import sql
import requests


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def read_rows(db, batch, lot):
    filters = {
        'lineage_edge_outbox': ('source_id=%s and target_id=%s', (lot, str(batch))),
        'batch_lineage_edges': ('source_id=%s and target_id=%s', (lot, str(batch))),
        'material_consumptions': ('production_batch_id=%s', (batch,)),
        'production_batches': ('id=%s', (batch,)),
        'material_batches': ('true', ()),
    }
    result = {}
    with db.cursor() as cur:
        for table, (predicate, args) in filters.items():
            cur.execute(sql.SQL("select * from {} where factory_id='F006' and " + predicate)
                        .format(sql.Identifier(table)), args)
            names = [field.name for field in cur.description]
            rows = [dict(zip(names, record)) for record in cur.fetchall()]
            result[table] = {row['id']: row for row in rows}
    return result


def restore(db, before, after, batch, lot):
    # Only undo the row produced by this operator and its direct effects.
    records = after['material_consumptions']
    if not records:
        check(after == before, 'unexpected stage change')
        return
    record, = records.values()
    check(record['batch_id'] == lot and record['recorded_by'] == 14 and record['quantity'] == 1
          and record['source_type'] == 'PRODUCTION_ISSUE', 'unrelated issue')
    with db, db.cursor() as cur:
        for table, rows in after.items():
            for key, row in rows.items():
                old = before[table].get(key)
                if old == row:
                    continue
                ident = sql.Identifier(table)
                where = sql.SQL(" where factory_id='F006' and id=%s")
                cur.execute(sql.SQL('select * from {}').format(ident) + where + sql.SQL(' for update'), (key,))
                check(cur.fetchone() == tuple(row.values()), 'stage changed during restore')
                if old is None:
                    if table != 'material_consumptions':
                        check(table in ('lineage_edge_outbox', 'batch_lineage_edges')
                              and row['operator_id'] == 14 and row['quantity_used'] == 1
                              and row['meta'].get('origin') == 'PROCESSING_SERVICE'
                              and row['meta'].get('refKey') == f"consumption:{record['id']}", 'unrelated edge')
                    cur.execute(sql.SQL('delete from {}').format(ident) + where, (key,))
                else:
                    allowed = {'updated_at', 'version'}
                    if table == 'material_batches' and key == lot:
                        allowed.update(['used_quantity', 'last_used_at'])
                    elif table == 'production_batches' and key == batch:
                        allowed.update(['material_cost', 'total_cost'])
                    fields = [name for name in old if old[name] != row[name]]
                    check(set(fields) <= allowed, 'unexpected fields ' + str(fields))
                    updates = sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(f)) for f in fields)
                    cur.execute(sql.SQL('update {} set {}').format(ident, updates) + where,
                                [old[f] for f in fields] + [key])
                check(cur.rowcount == 1, 'restore count')
        # Both stage timestamp triggers overwrite updated_at. Replay only that field
        # locally after normal updates and FK-checked deletes, before comparing every column.
        cur.execute("SET LOCAL session_replication_role = replica")
        for table, key in [('production_batches', batch), ('material_batches', lot)]:
            cur.execute(sql.SQL("update {} set updated_at=%s where factory_id='F006' and id=%s")
                        .format(sql.Identifier(table)), (before[table][key]['updated_at'], key))
        cur.execute("SET LOCAL session_replication_role = origin")
        check(read_rows(db, batch, lot) == before, 'restore mismatch')


@contextmanager
def first_issue(batch, lot):
    db = psycopg2.connect(host='127.0.0.1', port=15436, user='stage_bootstrap', dbname='cretas_stage_db')
    try:
        with db, db.cursor() as cur:
            cur.execute("select name from factories where id='F006'")
            check(cur.fetchone() == ('F006 Local Stage',), 'wrong database')
            before = read_rows(db, batch, lot)
            check(not before['material_consumptions'] and batch in before['production_batches'], 'need fresh batch')
            stock = before['material_batches'][lot]
            check(stock['status'] == 'AVAILABLE' and stock['receipt_quantity'] - stock['used_quantity']
                  - stock['reserved_quantity'] >= 1, 'need available lot')
        try:
            yield lambda: check(read_rows(db, batch, lot) == before, 'object changed stock')
            after = read_rows(db, batch, lot)
            changed = [k for k, v in before['material_batches'].items() if after['material_batches'][k] != v]
            check(changed == [lot], 'wrong lots changed')
            used = after['material_batches'][lot]['used_quantity']
            check(used - stock['used_quantity'] == Decimal(1), 'wrong deduction')
            check(len(after['material_consumptions']) == 1, 'wrong issue count')
            print('PG PASS', batch, lot, 'used', stock['used_quantity'], '->', used,
                  'other lots unchanged', len(before['material_batches']) - 1,
                  'consumption', list(after['material_consumptions']))
        finally:
            time.sleep(1)
            after = read_rows(db, batch, lot)
            restore(db, before, after, batch, lot)
            check(read_rows(db, batch, lot) == before, 'committed restore mismatch')
            print('PG restored', list(before))
    finally:
        db.close()


def run(batch, lot):
    check(os.environ.get('B877_STAGE_LOCK') == 'held', 'run via stage mutex wrapper')
    url = 'http://127.0.0.1:11010/api/mobile/'
    with requests.Session() as session:
        session.trust_env = False

        def post(path, body):
            return session.post(url + path, json=body, allow_redirects=False, timeout=15)

        user = post('auth/unified-login', {'username': 'f006_dept_admin', 'password': os.environ['STAGE_PASS']}).json()['data']
        check(user['factoryId'] == 'F006' and user['userId'] == 14, 'wrong actor')
        session.headers['Authorization'] = 'Bearer ' + user['accessToken']
        endpoint = f'F006/processing/batches/{batch}/material-consumption'
        item = {'materialBatchId': lot, 'quantity': 1}
        with first_issue(batch, lot) as unchanged:
            bad = post(endpoint, item)
            print('single object', bad.status_code, bad.json().get('success'))
            check(bad.json().get('success') is False, 'object accepted')
            unchanged()
            print('single object left PG unchanged')
            good = post(endpoint, [item])
            print('array', good.status_code, good.json().get('success'))
            check(good.status_code == 200 and good.json()['success'], 'array rejected')


if __name__ == '__main__':
    run(int(sys.argv[1]), sys.argv[2])
