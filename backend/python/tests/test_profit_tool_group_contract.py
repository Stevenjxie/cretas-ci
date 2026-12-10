"""Targeted checks for the trade port: no intent rows, no new or changed profit phrases.

Nothing here pins global state. Other teams may add or remove any unrelated phrase or
catalog intent, and may remove profit phrases (the intent table only shrinks), without
turning these tests red.
"""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
JAVA = ROOT / 'backend/java/cretas-api/src/main'
SNAPSHOT = Path(__file__).parent / 'data/profit_phrase_mapping_snapshot.json'
PROFIT_WORDS = r'(?:毛利|利润|净利|盈利)'
PROFIT_CODES = r'PROFIT|MARGIN'


def _port_migration():
    # Found by name, not version, so the release owner can renumber it. Only this port's file is read;
    # unrelated migrations stay independent of these tests.
    found = sorted((JAVA / 'resources/db/flyway').glob('V*__profit_intent_descriptions.sql'))
    assert len(found) == 1, found
    return found[0]


def test_trade_port_does_not_insert_or_revive_intents():
    flyway = JAVA / 'resources/db/flyway'
    migration = _port_migration().read_text(encoding='utf-8')
    sql = re.sub(r'--[^\n]*', '', migration)
    assert not re.search(r'\binsert\b', sql, re.I)
    assert not re.search(r'\b(?:is_active|deleted_at|tool_name)\s*=', sql, re.I)
    statements = [s.strip() for s in sql.split(';') if s.strip()]
    assert len(statements) == 3
    for statement in statements:
        assert re.fullmatch(r"UPDATE ai_intent_configs SET description = '[^']+'\s+"
                            r"WHERE intent_code = '[A-Z_]+' AND deleted_at IS NULL", statement), statement
    assert not list(flyway.glob('V*__shipped_gross_profit_intent.sql'))
    assert not list(flyway.glob('V*__uploaded_gross_profit_intent.sql'))


def test_migration_text_is_the_catalog_text():
    # One description, two copies: the DB row and the catalog must say the same thing.
    sql = _port_migration().read_text(encoding='utf-8')
    migrated = dict((code, text) for text, code in re.findall(
        r"SET description = '([^']+)'\s+WHERE intent_code = '([A-Z_]+)'", sql))
    catalog = json.loads((JAVA / 'resources/ai/factory-intent-catalog.json').read_text(encoding='utf-8'))
    wanted = {e['intent_code']: e['description'] for e in catalog['canonical_intents']
              if e['intent_code'] in ('INCOME_STATEMENT_QUERY', 'REPORT_SALES_MARGIN_SUMMARY', 'SKU_GROSS_MARGIN')}
    assert migrated == wanted


def targeted_profit_mappings(source):
    """Phrase-map lines whose phrase or intent code is about profit or margin."""
    return [line.strip() for line in source.splitlines()
            if line.strip().startswith('phraseToIntentMapping.put(')
            and (re.search(r'"[^"\n]*' + PROFIT_WORDS + r'[^"\n]*"', line) or re.search(PROFIT_CODES, line))]


def added_or_changed(source, snapshot):
    return sorted(set(targeted_profit_mappings(source)) - set(snapshot['profit_phrase_mappings']))


def _source():
    return (JAVA / 'java/com/cretas/aims/config/IntentKnowledgeBase.java').read_text(encoding='utf-8')


def _snapshot():
    return json.loads(SNAPSHOT.read_text(encoding='utf-8'))


SNAPSHOT_HINT = ('if this is intended, update tests/data/profit_phrase_mapping_snapshot.json in the same change; '
                 'this pin only guards the gross-profit phrase shortcuts and intent rows (card PORT-R5A-TRADE-1204), '
                 'it does not mean your phrase or intent is wrong')


def test_no_profit_phrase_added_or_changed():
    changed = added_or_changed(_source(), _snapshot())
    assert changed == [], f'profit phrase shortcut added or re-pointed: {changed}; {SNAPSHOT_HINT}'


def test_no_profit_intent_row_added_and_bound_tools_unchanged():
    snapshot = _snapshot()
    catalog = json.loads((JAVA / 'resources/ai/factory-intent-catalog.json').read_text(encoding='utf-8'))
    codes = {entry['intent_code']: entry['tool_name'] for entry in catalog['canonical_intents']}
    new_codes = sorted(code for code in codes if re.search(PROFIT_CODES, code)
                       and code not in snapshot['profit_intent_tools'])
    assert new_codes == [], f'profit or margin intent row added: {new_codes}; {SNAPSHOT_HINT}'
    assert 'REPORT_SHIPPED_GROSS_PROFIT' not in codes and 'REPORT_SHEET_GROSS_PROFIT' not in codes
    for code in ('REPORT_SALES_MARGIN_SUMMARY', 'SKU_GROSS_MARGIN', 'INCOME_STATEMENT_QUERY'):
        assert codes[code] == snapshot['profit_intent_tools'][code], (
            f'{code} is now bound to {codes[code]}; {SNAPSHOT_HINT}')


def test_detector_catches_profit_changes_and_ignores_everything_else():
    source, snapshot = _source(), _snapshot()
    # Positive controls: an added phrase, a re-pointed phrase and a new profit intent value all show up.
    assert added_or_changed(source + '\nphraseToIntentMapping.put("本月毛利", "REPORT_SALES_MARGIN_SUMMARY");', snapshot)
    assert added_or_changed(source + '\nphraseToIntentMapping.put("发货情况", "REPORT_SHIPPED_GROSS_PROFIT");', snapshot)
    existing = snapshot['profit_phrase_mappings'][0]
    assert added_or_changed(source.replace(existing, re.sub(r'"[A-Z_]+"\);$', '"REPORT_KPI_CHANGED");', existing), 1), snapshot)
    # Negative controls: unrelated additions and any removal stay green.
    assert added_or_changed(source + '\nphraseToIntentMapping.put("设备温度", "EQUIPMENT_QUERY");', snapshot) == []
    assert added_or_changed(source.replace(existing, '', 1), snapshot) == []
