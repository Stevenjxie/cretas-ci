import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, expect, it, vi } from 'vitest';
import { confirmLaborImport, getLaborReview, previewLaborImport } from '@/api/costLaborReview';
import { loadLocaleModule } from '@/i18n';
import { useT } from '@/i18n-pilot/useT';
import { setExplicitLocale } from '@/i18n/preferences';
import CostLaborReview from './CostLaborReview.vue';

vi.mock('@/api/costLaborReview', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/costLaborReview')>(),
  getLaborReview: vi.fn(),
  previewLaborImport: vi.fn(),
  confirmLaborImport: vi.fn(),
}));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));

afterEach(() => setExplicitLocale());

it.each([
  ['zh-CN', '当前人工金额', '已保存人工金额', '每批最多导入 50 个计划。'],
  ['en-US', 'Current labor cost', 'Saved labor cost', 'You can import up to 50 plans per batch.'],
  ['it-IT', 'Costo di manodopera attuale', 'Costo di manodopera salvato', 'Puoi importare fino a 50 piani per volta.'],
] as const)('labels the saved amount and import limit in %s', async (locale, currentLabel, savedLabel, limitHint) => {
  setExplicitLocale(locale);
  await loadLocaleModule('production');
  const date = '2026-11-27';
  vi.mocked(getLaborReview).mockResolvedValue({
    success: true, message: '', data: {
      filter: { startDate: date, endDate: date, process: '', productId: '', order: '' },
      dataAsOf: `${date}T00:00:00Z`, currency: 'CNY', amountsMasked: false, protectedReportsExcluded: false,
      statusCounts: {
        MATCHED: 0, UNMATCHED_RULE: 0, MISSING_HOURS: 0, MISSING_UNIT: 0, INCOMPARABLE_UNIT: 0,
        MISSING_QUANTITY: 0, INVALID_QUANTITY: 0, RULE_DISABLED: 0, RULE_REVOKED: 0,
      },
      externalStatusCounts: { NO_EXTERNAL_DATA: 0 },
      ruleTotal: null, externalTotal: null, differenceTotal: null, rows: [],
    },
  });
  vi.mocked(previewLaborImport).mockResolvedValue({
    success: true, message: '', data: {
      rows: [{ line: 2, planId: 'PLAN', planNumber: 'ORDER', before: 10, after: 40, error: null, hint: null }],
      changeCount: 1, total: 40, token: 'test-token', expiresAt: null,
    },
  });
  vi.mocked(confirmLaborImport).mockResolvedValue({
    success: true, message: '', data: { rows: [{ line: 2, planId: 'PLAN', actualLaborCost: 40 }], replayed: false },
  });
  const page = mount(CostLaborReview, {
    props: { factoryId: 'F-TEST', dates: [date, date] },
    global: {
      plugins: [ElementPlus],
      stubs: {
        ElDialog: {
          props: ['modelValue'],
          template: '<section v-if="modelValue" data-dialog><slot /><slot name="footer" /></section>',
        },
        ElButton: { template: '<button type="button"><slot /></button>' },
      },
    },
  });
  await flushPromises();
  const { t } = useT();
  const click = async (key: string) => {
    const label = t(`production.costLaborReview.${key}`);
    const button = page.findAll('button').find(node => node.text() === label);
    if (!button) throw new Error(`Missing button: ${label}`);
    await button.trigger('click');
  };
  await click('importOpen');
  const dialog = page.get('[data-dialog]');
  expect(dialog.text()).toContain(limitHint);
  const file = dialog.get('input[type=file]');
  Object.defineProperty(file.element, 'files', { value: [new File([], 'labor.xlsx')] });
  await file.trigger('change');
  await click('importValidate');
  await flushPromises();
  expect(previewLaborImport).toHaveBeenCalledWith('F-TEST', expect.any(File), expect.any(AbortSignal));
  expect(dialog.text()).toContain(currentLabel);
  expect(dialog.text()).not.toContain(savedLabel);

  await click('importConfirm');
  await click('importApply');
  await flushPromises();
  expect(confirmLaborImport).toHaveBeenCalledWith('F-TEST', 'test-token', expect.any(AbortSignal));
  expect(dialog.text()).toContain(savedLabel);
  expect(dialog.text()).not.toContain(currentLabel);
  expect(dialog.text()).toContain(new Intl.NumberFormat(locale, {
    style: 'currency', currency: 'CNY', currencyDisplay: 'code',
  }).format(40));
});
