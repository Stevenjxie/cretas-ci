import json
import subprocess
import sys
from pathlib import Path

SCRIPT = Path(__file__).parents[1] / 'scripts' / 'daily_ai_metrics.py'


def test_cli_aggregates_and_reports_missing(tmp_path):
    log = tmp_path / 'input.log'
    log.write_text('\n'.join([
        '2026-12-09 intent_decision_result purpose=WRITE_REQUEST purpose_parse=write_choice_fail f2_prime=1 fallback=EXECUTE/WRITE_A final=CLARIFY_CANDIDATES returned_cands=[WRITE_A,READ_B] query_len=3 model_abstained=1',
        '2026-12-09 intent_kb_on_abstain factory=F006 outcome=grounded',
        '2026-12-09 kb_answer_result {"outcome":"grounded","citations":2}',
        '2026-12-09 ai_cannot_confirm reason=purpose_unavailable',
        '2026-12-09 [llm_router] slot=extraction OK via local/qwen3:27b elapsed_ms=20 chain_ms=30',
        '2026-12-08 intent_decision_result f2_prime=0',
    ]), encoding='utf-8')
    csv = tmp_path / 'write.csv'
    csv.write_text('intent_code\nWRITE_A\n', encoding='utf-8')
    p = subprocess.run([sys.executable, str(SCRIPT), '--date', '2026-12-09', '--write-intents', str(csv), str(log)], capture_output=True, text=True, encoding='utf-8')
    assert p.returncode == 2
    out = json.loads(p.stdout)
    assert out['1_decision']['clarification_write_candidates']['rate'] == .5
    assert out['1_decision']['f2_prime'] == {'1': 1}
    assert out['2_short_abstention']['rate'] == 1
    assert out['3_kb']['grounded_with_citations']['rate'] == 1
    assert out['4_unresolved_broadens'] == 'NOT_MEASURED'
    assert out['5_write_clarification']['ai_cannot_confirm'] == 1
    assert out['5_write_clarification']['rate']['rate'] == 1
    assert out['6_extraction']['27b_elapsed_ms']['p95'] == 20


def test_old_logs_do_not_invent_new_measurements(tmp_path):
    log = tmp_path / 'old.log'
    log.write_text('2026-12-09 intent_decision_result f2_prime=1 purpose_parse=strict final=NONE\n2026-12-09 [llm_router] slot=extraction OK via local/qwen3:27b\n', encoding='utf-8')
    p = subprocess.run([sys.executable, str(SCRIPT), '--date', '2026-12-09', str(log)], capture_output=True, text=True, encoding='utf-8')
    assert p.returncode == 2
    out = json.loads(p.stdout)
    assert out['2_short_abstention'] == 'NOT_MEASURED'
    assert out['5_write_clarification']['ai_cannot_confirm'] == 'NOT_MEASURED'
    assert out['6_extraction']['27b_elapsed_ms'] == 'NOT_MEASURED'
