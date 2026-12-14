/**
 * 第7批 b (财务: 应收应付 / 期间结账 / 凭证模板) 迁移后的真实挂载断言:
 *  - 类型 / 状态 / 支付方式 / 对账结论显示中文, 不外露英文原码;
 *  - 无查看价格权限: 应收应付整页不渲染任何金额 (不显示 0);
 *  - 确认路径走 SalesConfirmModal: 点确认才发请求, 点取消不发请求。
 * vitest 里没有 Nuxt UI 插件, 用共享最小桩。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { reactive } from 'vue';
import { flushPromises, mount } from '@vue/test-utils';
import { nuxtUiStubs } from '@/__tests__/helpers/nuxtUiStubs';

const mocks = vi.hoisted(() => ({
  get: vi.fn(), post: vi.fn(), skips: vi.fn().mockResolvedValue({ success: true, data: [] }),
  auth: { factoryId: 'F006', user: { id: 1 } },
  perm: { canWrite: (_m?: string) => true, canViewPrice: true, getPermissionLevel: vi.fn(), canAccess: vi.fn() },
  list: vi.fn(), del: vi.fn(), setDefault: vi.fn(),
}));
vi.mock('@/api/request', () => ({ get: mocks.get, post: mocks.post, default: { get: vi.fn() } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => mocks.auth }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => mocks.perm }));
vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
  useRoute: () => ({ query: {}, fullPath: '/x' }),
}));
vi.mock('@/api/inventory', () => ({ getReturnRefundByRequest: vi.fn() }));
vi.mock('@/api/voucher', async (orig) => ({
  ...(await orig<typeof import('@/api/voucher')>()),
  listVoucherTemplates: mocks.list,
  deleteVoucherTemplate: mocks.del,
  setVoucherTemplateDefault: mocks.setDefault,
}));

import ArApPage from '../ar-ap/index.vue';
import PeriodPage from '../accounting-period/index.vue';
import TemplatePage from '../voucher-template/index.vue';

const stubs = { ...nuxtUiStubs, UIcon: { template: '<i />' }, USwitch: { template: '<span />' } };
const btn = (w: ReturnType<typeof mount>, label: string) => w.findAll('button').find(b => b.text() === label)!;
const confirmOk = (w: ReturnType<typeof mount>) => w.get('[data-testid="sales-confirm-ok"]');
const confirmCancel = (w: ReturnType<typeof mount>) => w.get('[data-testid="sales-confirm-cancel"]');

beforeEach(() => {
  for (const m of [mocks.get, mocks.post, mocks.list, mocks.del, mocks.setDefault]) m.mockReset();
  mocks.auth = reactive({ factoryId: 'F006', user: { id: 1 } });
  mocks.perm = reactive({ canWrite: () => true, canViewPrice: true,
    getPermissionLevel: vi.fn().mockReturnValue('rw'), canAccess: vi.fn().mockReturnValue(true) });
});

describe('ar-ap 应收应付', () => {
  const apRow = {
    id: 'ap1', transactionNumber: 'AP-1', transactionType: 'AP_INVOICE', counterpartyId: 's1', counterpartyName: '供应商乙',
    amount: 800, balanceAfter: 800, outstandingAmount: 800, paymentMethod: 'BANK_TRANSFER', transactionDate: '2026-11-01',
  };
  const setup = () => mocks.get.mockImplementation(async (url: string) => {
    if (url.endsWith('/finance/overview')) return { success: true, data: { totalReceivable: 1500, totalPayable: 800 } };
    if (url.endsWith('/finance/transactions')) return { success: true, data: { content: [apRow], totalElements: 1 } };
    return { success: true, data: [] };
  });

  it('待补账使用有权限的只读入口，未处理展示金额并可切换到已处理空列表', async () => {
    mocks.perm.getPermissionLevel.mockReturnValue('r');
    mocks.get.mockImplementation(async (url: string, config) => {
      if (!url.endsWith('/ar-posting-pending')) return { success: true, data: {} };
      const content = config.params.status === 'PENDING' ? [
        { deliveryNumber: 'SHIP-01', amount: 1234.5, failureReason: '客户缺失', createdAt: '2026-11-27T03:04:00' },
        { deliveryNumber: 'SHIP-02', amount: null, failureReason: '单价缺失' },
      ] : [];
      return { success: true, data: { content, totalElements: content.length } };
    });
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    expect(mocks.get.mock.calls.filter(([url]) => url.endsWith('/ar-posting-pending'))).toHaveLength(0);
    await btn(w, '待补账').trigger('click');
    await flushPromises();
    const panel = w.get('[data-testid="arap-pending-posting"]');
    expect(panel.text()).toContain('SHIP-01');
    expect(panel.text()).toContain('¥1,234.50');
    expect(panel.text()).toContain('客户缺失');
    expect(panel.text()).not.toContain('¥0.00');
    await btn(w, '已处理').trigger('click');
    await flushPromises();
    expect(mocks.get).toHaveBeenLastCalledWith('/F006/finance/ar-posting-pending',
      expect.objectContaining({ params: { status: 'RESOLVED', page: 1, size: 20 } }));
    expect(panel.text()).toContain('当前状态下没有待补账记录');
    expect(mocks.post).not.toHaveBeenCalled();
  });

  it.each([['-', true], ['rw', false]])('待补账须同时具备财务读和模块准入（%s / %s）', async (level, allowed) => {
    setup();
    mocks.perm.getPermissionLevel.mockReturnValue(level);
    mocks.perm.canAccess.mockReturnValue(allowed);
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    expect(btn(w, '待补账')).toBeUndefined();
    expect(mocks.get.mock.calls.filter(([url]) => url.endsWith('/ar-posting-pending'))).toHaveLength(0);
  });

  it('shows Chinese type and payment method, never the English codes', async () => {
    setup();
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('1,500.00');
    await btn(w, '应付账款').trigger('click');
    await flushPromises();
    expect(w.text()).toContain('应付挂账');
    expect(w.text()).toContain('银行转账');
    expect(w.text()).not.toMatch(/AP_INVOICE|BANK_TRANSFER/);
    expect(w.text()).toContain('¥800.00');
  });

  it('PROTO-DEMO-ARAP: 没有挂账单据时写明「尚未生成挂账单据」; 有单据(余额 0 也算)时不写', async () => {
    const mountWith = async (data: Record<string, unknown>) => {
      mocks.get.mockImplementation(async (url: string) => {
        if (url.endsWith('/finance/overview')) return { success: true, data };
        if (url.endsWith('/finance/transactions')) return { success: true, data: { content: [], totalElements: 0 } };
        return { success: true, data: [] };
      });
      const w = mount(ArApPage, { global: { stubs } });
      await flushPromises();
      return w;
    };
    const none = await mountWith({ totalReceivable: 0, totalPayable: 0, ledgerEntryCount: 0, hasLedgerEntries: false });
    expect(none.text()).toContain('本厂尚未生成挂账单据');
    expect(none.find('[data-testid="arap-overview"]').exists()).toBe(true);
    const zero = await mountWith({ totalReceivable: 0, totalPayable: 0, ledgerEntryCount: 3, hasLedgerEntries: true });
    expect(zero.text()).not.toContain('尚未生成挂账单据');
    expect(zero.find('[data-testid="arap-overview"]').exists()).toBe(true);
  });

  it('credit-note types are mapped to Chinese (no 未知状态 / raw code)', async () => {
    mocks.get.mockImplementation(async (url: string) => {
      if (url.endsWith('/finance/overview')) return { success: true, data: { totalReceivable: 1, totalPayable: 1 } };
      if (url.endsWith('/finance/transactions')) return { success: true, data: { content: [{ ...apRow, transactionType: 'AP_CREDIT_NOTE' }], totalElements: 1 } };
      return { success: true, data: [] };
    });
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    await btn(w, '应付账款').trigger('click');
    await flushPromises();
    expect(w.text()).toContain('应付冲减');
    expect(w.text()).not.toMatch(/AP_CREDIT_NOTE|未知状态/);
  });

  it('shows a ledger permission denial instead of the no-ledger message', async () => {
    const notice = '没有查看往来金额的权限';
    mocks.get.mockImplementation(async (url: string) => ({
      success: true, data: url.endsWith('/finance/overview') ? { arApAmountNotice: notice } : [],
    }));
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    expect(w.get('[data-testid="arap-amount-denied"]').text()).toBe(notice);
    expect(w.text()).not.toContain('尚未生成挂账单据');
  });

  // B646: 后端按权限把金额置 null 时 (例如平台账号跨厂), null 不能被当成 0 算出「¥0.00 净应付」。
  it('B646: masked (null) overview amounts are shown as 按权限不显示, never as ¥0.00 / 净应付', async () => {
    mocks.get.mockImplementation(async (url: string) => ({
      success: true,
      data: url.endsWith('/finance/overview')
        ? { totalReceivable: null, totalPayable: null, netPosition: null, overdueReceivable: null, overduePayable: null,
          receivableCount: 2, payableCount: 3, overdueARCount: 1, overdueAPCount: 0, hasLedgerEntries: true }
        : [],
    }));
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    const cards = w.get('[data-testid="arap-overview"]');
    expect(cards.findAll('.stat-value').map(v => v.text())).toEqual(Array(4).fill('按权限不显示'));
    expect(cards.text()).not.toContain('¥');
    expect(cards.text()).not.toMatch(/净应付|净应收/);
    expect(cards.text()).toContain('2 家客户未结');
  });

  it('B646: one side masked is still not a net amount; real zeros stay ¥0.00', async () => {
    const mountWith = async (data: Record<string, unknown>) => {
      mocks.get.mockImplementation(async (url: string) => ({ success: true, data: url.endsWith('/finance/overview') ? data : [] }));
      const w = mount(ArApPage, { global: { stubs } });
      await flushPromises();
      return w.get('[data-testid="arap-overview"]');
    };
    const half = await mountWith({ totalReceivable: 500, totalPayable: null, overdueReceivable: 5, overduePayable: null });
    expect(half.get('.stat-card.ar .stat-value').text()).toBe('¥500.00');
    expect(half.get('.stat-card.net .stat-value').text()).toBe('按权限不显示');
    expect(half.get('.stat-card.net .stat-sub').text()).toBe('按权限不显示');
    expect(half.get('.stat-card.overdue .stat-value').text()).toBe('按权限不显示');
    const zero = await mountWith({ totalReceivable: 0, totalPayable: 0, overdueReceivable: 0, overduePayable: 0 });
    expect(zero.findAll('.stat-value').map(v => v.text())).toEqual(Array(4).fill('¥0.00'));
    expect(zero.get('.stat-card.net .stat-sub').text()).toBe('净应付');
  });

  it('B646: masked aging rows show the notice and 按权限不显示 in every bucket', async () => {
    const notice = '没有查看往来金额的权限';
    mocks.get.mockImplementation(async (url: string) => {
      if (url.endsWith('/finance/overview')) return { success: true, data: { arApAmountNotice: notice } };
      if (url.endsWith('/finance/aging')) {
        return { success: true, data: [{ counterpartyId: 'c1', counterpartyName: '客户甲', arApAmountNotice: notice,
          total: null, current: null, days1_30: null, days31_60: null, days61_90: null, days91_120: null, days120plus: null }] };
      }
      return { success: true, data: { content: [], totalElements: 0 } };
    });
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    await btn(w, '账龄分析').trigger('click');
    await flushPromises();
    expect(w.get('[data-testid="arap-aging-denied"]').text()).toBe(notice);
    const table = w.get('[data-testid="arap-aging-table"]');
    expect(table.text()).toContain('客户甲');
    expect(table.text().match(/按权限不显示/g)).toHaveLength(7);
    expect(table.text()).not.toContain('¥');
  });

  it('price-masked: no tabs, no money anywhere, not even a 0', async () => {
    mocks.perm.canViewPrice = false;
    setup();
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('您没有查看价格/财务数据的权限');
    expect(w.text()).not.toMatch(/1,500|¥0|0\.00/);
  });

  it('settle path: confirm sends the settlement, cancel sends nothing', async () => {
    setup();
    mocks.post.mockResolvedValue({ success: true, data: {}, message: '付款核销成功' });
    const w = mount(ArApPage, { global: { stubs } });
    await flushPromises();
    await btn(w, '应付账款').trigger('click');
    await flushPromises();
    await btn(w, '付款并核销').trigger('click');
    await flushPromises();
    expect(w.get('[data-testid="settle-summary"]').text()).toContain('供应商乙');
    await w.get('[data-testid="settle-reference"]').setValue('BANK-001');
    await btn(w, '确认付款').trigger('click');
    await flushPromises();
    expect(w.get('[data-testid="sales-confirm-message"]').text()).toContain('供应商乙');
    await confirmCancel(w).trigger('click');
    await flushPromises();
    expect(mocks.post).not.toHaveBeenCalled();

    await btn(w, '确认付款').trigger('click');
    await flushPromises();
    await confirmOk(w).trigger('click');
    await flushPromises();
    expect(mocks.post).toHaveBeenCalledTimes(1);
    expect(mocks.post.mock.calls[0][0]).toBe('/F006/finance/payables/ap1/settlements');
    expect(mocks.post.mock.calls[0][1]).toMatchObject({ supplierId: 's1', amount: 800, paymentMethod: 'BANK_TRANSFER', paymentReference: 'BANK-001' });
  });
});

describe('accounting-period 期间结账', () => {
  const period = (status: string, month = 1) => ({
    id: `p${month}`, factoryId: 'F006', year: 2026, month, status, adjustDeadline: '2026-02-01T00:00:00Z',
    reportReadyAt: '2026-02-01T00:00:00Z', reconciliationStatus: 'PASS', netProfitSnapshot: 12,
  });
  const skipPath = '/F006/finance/accounting-periods/inventory-snapshot-skips';
  const setup = (rows: unknown[]) => mocks.get.mockImplementation(async (url: string) =>
    url === skipPath ? mocks.skips() : { success: true, data: rows });

  it.each([
    [403, false],
    [500, true],
    [undefined, true],
  ] as const)('snapshot request status %s shows warning = %s', async (status, warning) => {
    setup([period('CLOSED'), period('PENDING_CLOSE', 3)]);
    mocks.skips.mockClear().mockRejectedValueOnce(Object.assign(new Error('fetch failed'), { status }));
    const w = mount(PeriodPage, { global: { stubs } });
    await flushPromises();
    expect(mocks.get).toHaveBeenCalledWith(skipPath, { _silent: true });
    expect(mocks.skips).toHaveBeenCalledTimes(1);
    expect(w.text().includes('无法读取库存快照')).toBe(warning);
    expect(btn(w, '确认结账').attributes('disabled')).toBeUndefined();
  });

  it.each([{}, { success: true, data: [null] }, { success: true, data: [{}] }])(
    'warns on malformed snapshot response %j', async response => {
      setup([period('CLOSED')]);
      mocks.skips.mockResolvedValueOnce(response);
      const w = mount(PeriodPage, { global: { stubs } });
      await flushPromises();
      expect(w.text()).toContain('无法读取库存快照');
    },
  );

  it('shows skipped materials and reasons without disabling close', async () => {
    setup([period('CLOSED'), period('PENDING_CLOSE', 3)]);
    mocks.skips.mockResolvedValueOnce({ success: true, data: [
      { periodId: 'p1', materialId: 'RM-42', reason: 'OWNERSHIP_UNRESOLVED' },
      { periodId: 'p1', materialId: 'RM-43', reason: 'INVALID_SETTLEMENT_REVERSAL' },
    ] });
    const w = mount(PeriodPage, { global: { stubs } });
    await flushPromises();
    for (const text of ['RM-42', 'RM-43', '归属', '撤销']) expect(w.text()).toContain(text);
    expect(btn(w, '确认结账').attributes('disabled')).toBeUndefined();
  });

  it('Chinese status and reconciliation result, no English codes', async () => {
    setup([period('CLOSED'), period('OPEN', 2), period('PENDING_CLOSE', 3)]);
    const w = mount(PeriodPage, { global: { stubs } });
    await flushPromises();
    for (const t of ['已结账', '开账中', '审批中', '对账 通过']) expect(w.text()).toContain(t);
    expect(w.text()).not.toMatch(/对账 PASS|PENDING_CLOSE/);
  });

  it('confirm-close path: cancel posts nothing, confirm posts confirm-close', async () => {
    setup([period('PENDING_CLOSE', 3)]);
    mocks.post.mockResolvedValue({ success: true, data: period('CLOSED', 3) });
    const w = mount(PeriodPage, { global: { stubs } });
    await flushPromises();
    await btn(w, '确认结账').trigger('click');
    await flushPromises();
    expect(w.get('[data-testid="sales-confirm-message"]').text()).toContain('2026-03');
    await confirmCancel(w).trigger('click');
    await flushPromises();
    expect(mocks.post).not.toHaveBeenCalled();

    await btn(w, '确认结账').trigger('click');
    await flushPromises();
    await confirmOk(w).trigger('click');
    await flushPromises();
    expect(mocks.post).toHaveBeenCalledWith('/F006/finance/accounting-periods/confirm-close', { year: 2026, month: 3 });
  });

  it('read-only account: close/reopen buttons are disabled', async () => {
    mocks.perm.canWrite = () => false;
    setup([period('OPEN')]);
    const w = mount(PeriodPage, { global: { stubs } });
    await flushPromises();
    expect(btn(w, '发起结账').attributes('disabled')).toBeDefined();
  });
});

describe('voucher-template 凭证模板', () => {
  const tpl = { id: 't1', voucherType: 'SALES_RECEIPT', name: '销售收款-标准', isActive: true, isDefault: false, entries: [{}, {}] };

  it('Chinese voucher type and status, entry count', async () => {
    mocks.list.mockResolvedValue([tpl]);
    const w = mount(TemplatePage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('销售收款');
    expect(w.text()).toContain('启用');
    expect(w.text()).toContain('2 行');
    expect(w.text()).not.toContain('SALES_RECEIPT');
  });

  it('delete path: cancel keeps the template, confirm deletes it', async () => {
    mocks.list.mockResolvedValue([tpl]);
    mocks.del.mockResolvedValue(undefined);
    const w = mount(TemplatePage, { global: { stubs } });
    await flushPromises();
    await btn(w, '删除').trigger('click');
    await flushPromises();
    expect(w.get('[data-testid="sales-confirm-message"]').text()).toContain('销售收款-标准');
    await confirmCancel(w).trigger('click');
    await flushPromises();
    expect(mocks.del).not.toHaveBeenCalled();

    await btn(w, '删除').trigger('click');
    await flushPromises();
    await confirmOk(w).trigger('click');
    await flushPromises();
    expect(mocks.del).toHaveBeenCalledWith('F006', 't1');
  });
});
