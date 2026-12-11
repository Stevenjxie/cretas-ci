import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { nuxtUiStubs } from '@/__tests__/helpers/nuxtUiStubs';
import { loadLocaleModule, whenLocaleReady } from '@/i18n';
import { setExplicitLocale, setLocaleContext } from '@/i18n/preferences';
import Ledger from '../index.vue';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
const identity = vi.hoisted(() => ({ factoryId: 'F001', user: { id: 1 } }));
const permission = vi.hoisted(() => ({ canViewPrice: true }));

vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({ push: vi.fn(), replace: vi.fn() }) }));
vi.mock('@/api/request', () => ({ get: api.get, post: api.post }));
vi.mock('@/api/inventory', () => ({ getReturnRefundByRequest: vi.fn() }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => identity }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canViewPrice: permission.canViewPrice, canWrite: () => true }),
}));

const stubs = { ...nuxtUiStubs, UIcon: { template: '<i />' } };
const NOTES = {
  'zh-CN': {
    overview: '流水应收净额：挂账减已批调整、退款和收款',
    aging: '仅含有到期日的未清发票',
    diff: '所以两处合计可能不同',
  },
  'en-US': {
    overview: 'Ledger net receivable: postings minus approved adjustments, refunds and receipts',
    aging: 'Only open invoices with a due date',
    diff: 'so the two totals can differ',
  },
  'it-IT': {
    overview: 'Crediti netti a libro: registrazioni meno rettifiche approvate, rimborsi e incassi',
    aging: 'Solo fatture aperte con data di scadenza',
    diff: 'i due totali possono quindi differire',
  },
} as const;

beforeEach(() => {
  vi.clearAllMocks();
  permission.canViewPrice = true;
  api.get.mockImplementation((url: string) => {
    if (url.endsWith('/finance/overview')) return Promise.resolve({ success: true, data: { totalReceivable: 487050.91, receivableCount: 7, hasLedgerEntries: true } });
    return Promise.resolve({ success: true, data: [] });
  });
});
afterEach(() => { localStorage.clear(); setLocaleContext(); });

describe('应收概览与账龄的口径说明', () => {
  it.each(['zh-CN', 'en-US', 'it-IT'] as const)('%s: 概览与账龄页签各显示口径说明和差异说明', async (locale) => {
    await loadLocaleModule('common');
    setExplicitLocale(locale);
    await whenLocaleReady();
    const wrapper = mount(Ledger, { global: { stubs } });
    await flushPromises();
    const note = NOTES[locale];
    expect(wrapper.get('[data-testid="arap-overview-basis"]').text()).toContain(note.overview);
    expect(wrapper.get('[data-testid="arap-overview-basis"]').text()).toContain(note.diff);
    const agingTab = wrapper.findAll('button').find(b => b.text() === '账龄分析')!;
    await agingTab.trigger('click');
    await flushPromises();
    expect(wrapper.get('[data-testid="arap-aging-basis"]').text()).toContain(note.aging);
    expect(wrapper.get('[data-testid="arap-aging-basis"]').text()).toContain(note.diff);
    wrapper.unmount();
  });

  it('无价格权限档：金额被遮盖时口径说明仍然显示', async () => {
    permission.canViewPrice = false;
    api.get.mockImplementation((url: string) => {
      if (url.endsWith('/finance/overview')) return Promise.resolve({ success: true, data: { arApAmountNotice: '无权查看金额' } });
      return Promise.resolve({ success: true, data: [] });
    });
    const wrapper = mount(Ledger, { global: { stubs } });
    await flushPromises();
    expect(wrapper.find('[data-testid="arap-amount-denied"]').exists()).toBe(true);
    expect(wrapper.get('[data-testid="arap-overview-basis"]').text()).toContain(NOTES['zh-CN'].overview);
    wrapper.unmount();
  });
});
