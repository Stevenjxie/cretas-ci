/** 后端按价格权限去掉金额时: 说明权限、计数照常、不把 null 显示成 ¥ 0.00; 真实的 0 仍显示。 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils';
import { i18n } from '@/i18n';
import Daily from '../daily.vue';
import Monthly from '../monthly.vue';
import Yearly from '../yearly.vue';

const { pythonFetchMock } = vi.hoisted(() => ({ pythonFetchMock: vi.fn() }));
vi.mock('@/api/smartbi/common', () => ({
  pythonFetch: (...args: unknown[]) => pythonFetchMock(...args),
  getFactoryId: () => 'F006',
}));

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-alert': { props: ['title'], template: '<div role="alert">{{ title }}</div>' },
  'el-date-picker': true,
  'el-input-number': true,
  'el-table': { props: ['data'], template: '<div class="el-table"><slot /></div>' },
  'el-table-column': { props: ['label'], template: '<div class="col">{{ label }}<slot :row="{ taxableAmount: 0, totalAmountWithTax: 0, taxAmount: 0 }" /></div>' },
};
const counts = { date: '2026-10-01', yearMonth: '2026-10', year: 2026, orderCount: 7 };
const money = (value: number | null) => ({ totalAmountWithTax: value, taxableAmount: value, taxAmount: value, paid: value, unpaid: value });
const reply = (value: number | null, extra: object) => ({
  success: true, message: 'ok',
  data: { ...counts, ...money(value), daily: [{ date: '2026-10-01', orderCount: 7, ...money(value) }],
    monthly: [{ month: 10, orderCount: 7, ...money(value) }], ...extra },
});

let wrapper: VueWrapper | undefined;
const initialLocale = i18n.global.locale.value;
beforeEach(() => { pythonFetchMock.mockReset(); });
afterEach(() => { wrapper?.unmount(); i18n.global.locale.value = initialLocale; });

async function show(component: object, body: unknown): Promise<VueWrapper> {
  pythonFetchMock.mockResolvedValue(body);
  wrapper = mount(component as never, { global: { stubs, directives: { loading: {} } } }) as VueWrapper;
  await flushPromises();
  return wrapper;
}

describe.each([['daily', Daily], ['monthly', Monthly], ['yearly', Yearly]])('%s report', (_name, component) => {
  it('says why amounts are missing instead of showing 0', async () => {
    const w = await show(component, reply(null, { amountsHidden: true }));
    expect(w.get('[data-testid="amounts-hidden-note"]').text()).toBe('当前权限下不显示金额');
    expect(w.text()).toContain('7');
    expect(w.text()).not.toContain('¥');
    expect(w.text()).not.toContain('未税金额');
  });

  it('shows a real zero as zero, and an unknown as a dash', async () => {
    const zero = await show(component, reply(0, {}));
    expect(zero.find('[data-testid="amounts-hidden-note"]').exists()).toBe(false);
    expect(zero.text()).toContain('¥ 0.00');
    expect(zero.text()).toContain('未税金额');
    zero.unmount();
    const unknown = await show(component, reply(null, { daily: [], monthly: [] }));
    expect(unknown.text()).toContain('—');
    expect(unknown.text()).not.toContain('¥');
  });

  it.each([['en-US', 'Amounts are not shown with your current permissions'],
    ['it-IT', 'Gli importi non sono visibili con le autorizzazioni attuali']])('explains it in %s', async (locale, text) => {
    i18n.global.locale.value = locale as never;
    const w = await show(component, reply(null, { amountsHidden: true }));
    expect(w.get('[data-testid="amounts-hidden-note"]').text()).toBe(text);
  });
});
