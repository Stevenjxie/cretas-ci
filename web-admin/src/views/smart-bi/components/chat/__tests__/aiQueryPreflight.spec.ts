import { describe, expect, it } from 'vitest';
import { canContinueAfterPreflight } from '../aiQueryRoute';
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

  it('falls through before the operation card consumes the denial', () => {
    const handler = page.slice(page.indexOf('async function tryJavaIntentChat('));
    const card = handler.indexOf('OPERATION_CARD_STATUSES.has(responseStatus)');
    expect(card).toBeGreaterThan(0);
    expect(handler.slice(0, card)).toMatch(/canContinueAfterPreflight\(res,[^;]+?\)\)\s*\{\s*return 'fall-through';/);
    expect(handler).toContain("const autoSelectUpload = intentResult === 'fall-through' && automaticSource");
  });
});
