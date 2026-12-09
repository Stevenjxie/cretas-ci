"""Branch-independent checks for trade-port migration and phrase snapshot."""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
JAVA = ROOT / 'backend/java/cretas-api/src/main'

def test_trade_port_does_not_insert_or_revive_intents():
    # Restrict to this port's migration; unrelated future migrations remain independent.
    migration = (JAVA / 'resources/db/flyway/V20261204_99__shipped_gross_profit_intent.sql').read_text(encoding='utf-8')
    assert not re.search(r'\binsert\s+into\s+(?:\w+\.)?ai_intent_configs\b', migration, re.I)
    assert not re.search(r'\b(?:is_active\s*=\s*true|deleted_at\s*=\s*null)', migration, re.I)
    assert not (JAVA / 'resources/db/flyway/V20261204_100__uploaded_gross_profit_intent.sql').exists()

def targeted_profit_mappings(source):
    return [line.strip() for line in source.splitlines() if line.strip().startswith('phraseToIntentMapping.put(')
            and re.search(r'"[^"\n]*(?:毛利|利润|净利|盈利)[^"\n]*"', line)]

def test_phrase_mapping_snapshot_and_catalog():
    source = (JAVA / 'java/com/cretas/aims/config/IntentKnowledgeBase.java').read_text(encoding='utf-8')
    lines = targeted_profit_mappings(source)
    snapshot = json.loads((Path(__file__).parent / 'data/profit_phrase_mapping_snapshot.json').read_text(encoding='utf-8'))
    assert lines == snapshot['profit_phrase_mappings']
    catalog = json.loads((JAVA / 'resources/ai/factory-intent-catalog.json').read_text(encoding='utf-8'))
    codes = {entry['intent_code']: entry['tool_name'] for entry in catalog['canonical_intents']}
    assert sorted(code for code in codes if re.search(r'PROFIT|MARGIN', code)) == snapshot['profit_intent_codes']
    assert codes['REPORT_SALES_MARGIN_SUMMARY'] == 'report_sales_margin_summary'
    assert 'REPORT_SHIPPED_GROSS_PROFIT' not in codes and 'REPORT_SHEET_GROSS_PROFIT' not in codes

def test_unrelated_phrase_does_not_change_profit_snapshot():
    source = (JAVA / 'java/com/cretas/aims/config/IntentKnowledgeBase.java').read_text(encoding='utf-8')
    assert targeted_profit_mappings(source) == targeted_profit_mappings(source + '\nphraseToIntentMapping.put("设备温度", "EQUIPMENT_QUERY");')
