import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import type { ShortageCase, ShortageCaseDetail, ShortageOutcomeCheck } from '@/api/shortageCases';
import { CompatTable } from '@/components/compat';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import { loadLocaleModule } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import ShortageCases from '../index.vue';

const { prompt, decide, list, detail, checks } = vi.hoisted(() => ({
  prompt: vi.fn().mockRejectedValue('cancel'),
  decide: vi.fn(),
  list: vi.fn(),
  detail: vi.fn(),
  checks: vi.fn(),
}));

vi.mock('@/components/compat/messages', () => ({
  useCompatMessages: () => ({ ElMessageBox: { prompt } }),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F-TEST' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('@/api/shortageCases', () => ({
  listShortageCases: list,
  getShortageCase: detail,
  refreshShortageCase: vi.fn(),
  getProcurementProposals: vi.fn().mockResolvedValue({ success: true, data: [] }),
  createProcurementDraft: vi.fn(),
  decideShortageCase: decide,
  proposeReschedule: vi.fn(),
  applyReschedule: vi.fn(),
  getOutcomeChecks: checks,
  recheckOutcome: vi.fn(),
}));

const shortageCase: ShortageCase = {
  id: 'case-1', sourceType: 'SALES_ORDER', sourceId: 'so-1', salesOrderNumber: 'SO-1',
  salesOrderStatus: null, salesOrderStatusLabel: null, stage: 'GAP_RESOLVED',
  stageLabel: '', ownerRole: 'procurement_manager', ownerUserId: null, gapLineCount: 0,
  gapResolvedAt: null, lastRefreshedAt: '2026-11-26T10:00:00',
  lastRefreshReason: 'SO_FINANCE_APPROVED', closedAt: null, createdAt: '2026-11-26T10:00:00',
};
const amounts = {
  requiredQty: 2, releasedQty: 2, inspectingQty: 0, onOrderQty: 0, onOrderUnitMismatchLines: 0, gapQty: 0,
};
const caseDetail: ShortageCaseDetail = {
  case: shortageCase,
  lines: [
    { ...amounts, materialTypeId: 'default', materialName: 'Pack', unit: null, unitLabel: null },
    { ...amounts, materialTypeId: 'kg', materialName: 'Salt', unit: 'kg', unitLabel: 'kg' },
    { ...amounts, materialTypeId: 'count', materialName: 'Label', unit: 'pcs', unitLabel: '个' },
    { ...amounts, materialTypeId: 'animal', materialName: 'Chicken', unit: '只', unitLabel: '只' },
    { ...amounts, materialTypeId: 'item', materialName: 'Spare part', unit: 'pcs', unitLabel: '件' },
    { ...amounts, materialTypeId: 'custom', materialName: 'Cart', unit: '专用车', unitLabel: '专用车' },
  ],
  events: [],
};
const outcome: ShortageOutcomeCheck = {
  id: 1, actionId: 2, trigger: 'PURCHASE_DRAFT', verdict: 'ACHIEVED', verdictLabel: 'OK',
  gapClosed: true, openGapLines: 0, dueDate: null, latestPlannedEnd: null, lateScheduleCount: 0,
  supplyReadyDate: null, detail: 'Checked', createdAt: '2026-11-26T10:00:00',
};

const translations = [
  {
    locale: 'zh-CN', cancel: '取消', manual: '转人工', close: '关闭', closeButton: '关闭（缺口已解决）',
    reason: (action: string) => `请写明${action}的原因（必填）`, unit: '个', counts: ['个', '只', '件'], trigger: '生成采购草稿后',
  },
  {
    locale: 'en-US', cancel: 'Cancel', manual: 'Refer for manual handling', close: 'Close', closeButton: 'Closed (shortage resolved)',
    reason: (action: string) => `Enter a reason for “${action}” (required)`, unit: 'items', counts: ['unit', 'head', 'item'], trigger: 'After creating the purchase draft',
  },
  {
    locale: 'it-IT', cancel: 'Annullare', manual: 'Passare alla gestione manuale', close: 'Chiudere', closeButton: 'Chiuso (carenza risolta)',
    reason: (action: string) => `Indicare il motivo per «${action}» (obbligatorio)`, unit: 'elementi', counts: ['unità', 'capo', 'articolo'], trigger: 'Dopo aver creato la bozza di acquisto',
  },
];

async function mountAndOpen() {
  setExplicitLocale('zh-CN');
  await flushPromises();
  list.mockResolvedValue({ success: true, data: [shortageCase] });
  detail.mockResolvedValue({ success: true, data: caseDetail });
  checks.mockResolvedValue({ success: true, data: [outcome] });
  await loadLocaleModule('production');
  const wrapper = mount(ShortageCases, {
    global: { stubs: { ...nuxtPilotStubs, CompatSwitch: true }, directives: { loading: () => {} } },
  });
  await flushPromises();
  wrapper.getComponent(CompatTable).vm.$emit('row-click', shortageCase, undefined, new Event('click'));
  await flushPromises();
  return wrapper;
}

afterEach(() => {
  setExplicitLocale();
  vi.clearAllMocks();
});

describe('shortage case locale switching', () => {
  it('opens cancellation and other decision prompts in the current language on the same page', async () => {
    const wrapper = await mountAndOpen();
    for (const { locale, cancel, manual, close, closeButton, reason } of translations) {
      setExplicitLocale(locale);
      await flushPromises();
      const buttons = wrapper.get('.decision-bar').findAll('button');
      for (const [buttonText, label] of [[cancel, cancel], [manual, manual], [closeButton, close]]) {
        const button = buttons.find(candidate => candidate.text() === buttonText);
        expect(button, `${locale}: expected ${buttonText} among ${buttons.map(item => item.text()).join(', ')}`).toBeDefined();
        await button!.trigger('click');
        expect(prompt).toHaveBeenLastCalledWith(reason(label), label, expect.any(Object));
        await flushPromises();
      }
    }
    expect(prompt).toHaveBeenCalledTimes(9);
    expect(decide).not.toHaveBeenCalled();
  });

  it('switches missing and known units on the open detail and preserves custom labels', async () => {
    const wrapper = await mountAndOpen();
    for (const { locale, unit, counts } of translations) {
      setExplicitLocale(locale);
      await flushPromises();
      for (const [material, amount] of [
        ['Pack', `2 ${unit}`], ['Salt', '2 kg'], ['Cart', '2 专用车'],
        ['Label', `2 ${counts[0]}`], ['Chicken', `2 ${counts[1]}`], ['Spare part', `2 ${counts[2]}`],
      ]) {
        const row = wrapper.findAll('tr').find(candidate => candidate.find('td').exists() && candidate.get('td').text() === material);
        expect(row, `${locale} material: ${material}`).toBeDefined();
        expect(row!.findAll('td')[1].text()).toBe(amount);
      }
    }
    expect(detail).toHaveBeenCalledTimes(1);
  });

  it('updates the outcome check trigger label on the same page', async () => {
    const wrapper = await mountAndOpen();
    for (const { locale, trigger } of translations) {
      setExplicitLocale(locale);
      await flushPromises();
      expect(wrapper.get('.verdict .hint').text()).toBe(`${trigger} · 2026-11-26 10:00`);
    }
  });
});
