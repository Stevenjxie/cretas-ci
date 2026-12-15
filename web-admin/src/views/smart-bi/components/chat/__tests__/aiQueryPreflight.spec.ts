import { describe, expect, it } from 'vitest';
import { canContinueAfterPreflight, canContinueAfterMiss } from '../aiQueryRoute';
import page from '../../../AIQuery.vue?raw';

const automatic = { tab: 'consult', sourceBound: false, automaticSource: true } as const;
const refusal = {
  status: 'PERMISSION_DENIED', permissionDenialSource: 'PREFLIGHT', aiMode: 'READ',
  intentRecognized: false, intentCode: null, intentName: null, message: '', formattedText: '',
} as const;

describe('AIQuery automatic upload selection', () => {
  it('continues only for an unbound preflight refusal', () => {
    expect(canContinueAfterPreflight(refusal, automatic)).toBe(true);
    expect(canContinueAfterPreflight({ ...refusal, permissionDenialSource: 'MODEL_CHOICE' }, automatic)).toBe(false);
    expect(canContinueAfterPreflight({ ...refusal, permissionDenialSource: undefined }, automatic)).toBe(false);
    expect(canContinueAfterPreflight(refusal, { ...automatic, sourceBound: true })).toBe(false);
    expect(canContinueAfterPreflight(refusal, { ...automatic, automaticSource: false })).toBe(false);
    expect(canContinueAfterPreflight(refusal, { ...automatic, tab: 'operate' })).toBe(false);
    expect(canContinueAfterPreflight({ ...refusal, aiMode: 'WRITE' }, automatic)).toBe(false);
    expect(canContinueAfterPreflight({ ...refusal, kbOutcome: 'cannot_confirm' }, automatic)).toBe(false);
  });

  it('preserves decisions even when recognition is false', () => {
    const miss = { ...refusal, status: 'NO_MATCH', permissionDenialSource: undefined };
    const suggestedActions = [{ actionCode: 'SELECT_INTENT', actionName: 'A' }];
    expect(canContinueAfterPreflight({ ...refusal, suggestedActions }, automatic)).toBe(false);
    expect(canContinueAfterMiss(miss)).toBe(true);
    for (const status of ['NEED_CLARIFICATION', 'READ_MODE_WRITE_BLOCKED', 'PERMISSION_DENIED', 'FAILED', 'UNKNOWN']) {
      expect(canContinueAfterMiss({ ...miss, status })).toBe(false);
    }
    expect(canContinueAfterMiss({ ...miss, requiredPermission: 'read' })).toBe(false);
    expect(canContinueAfterMiss({ ...miss, aiMode: 'WRITE' })).toBe(false);
    expect(canContinueAfterMiss({ ...miss, suggestedActions })).toBe(false);
    const handler = page.slice(page.indexOf('async function tryJavaIntentChat('), page.indexOf('function precedingChartContext'));
    // 3 exits: PREFLIGHT refusal, B230 multi-report READ clarification on 全部数据, genuine miss.
    expect(handler.match(/return 'fall-through'/g)).toHaveLength(3);
    expect(handler).toContain('!canContinueAfterMiss(res)');
    expect(handler).toContain("selectedUploadId.value === ALL_DATA_SOURCE_ID && dataSources.value.length > 0");
  });

  it('falls through before the operation card consumes the denial', () => {
    const handler = page.slice(page.indexOf('async function tryJavaIntentChat('));
    const card = handler.indexOf('OPERATION_CARD_STATUSES.has(responseStatus)');
    expect(card).toBeGreaterThan(0);
    expect(handler.slice(0, card)).toMatch(/canContinueAfterPreflight\(res,[^;]+?\)\)\s*\{\s*return 'fall-through';/);
    expect(handler).toContain("const autoSelectUpload = intentResult === 'fall-through' && automaticSource");
  });
});
