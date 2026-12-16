/**
 * 第6批 (财务) 迁移后的真实挂载断言:
 *  - 金额列权限遮蔽: 无权限整列去掉, DOM 里既没有列头也没有数值 (不显示 0);
 *  - 状态 / 类型 / 来源业务显示中文, 不外露英文原码;
 *  - 备注里的内部键值 (XXX_ID=uuid) 不外露;
 *  - 进销存台账: 物料从下拉选 (不再手填 UUID), null 金额 = 「—」、真实 0 = 0.00;
 *  - 批量过账失败明细显示凭证字号, 不显示 UUID。
 * vitest 里没有 Nuxt UI 插件, 用共享最小桩 (UTable 真的渲染每行每列)。
 */
import { loadLocaleModule, whenLocaleReady } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent, h, reactive } from 'vue';
import { flushPromises, mount } from '@vue/test-utils';
import { nuxtUiStubs } from '@/__tests__/helpers/nuxtUiStubs';
import { cleanFinanceRemark, maskedAmount } from '../financeDisplay';

const mocks = vi.hoisted(() => ({
  get: vi.fn(), post: vi.fn(),
  auth: { factoryId: 'F006' },
  perm: { canWrite: (_m?: string) => true, canAccess: (_m?: string) => true, canViewPrice: true },
  listVouchers: vi.fn(), batchPost: vi.fn(),
  listRedline: vi.fn(),
}));
vi.mock('@/api/request', () => ({ get: mocks.get, post: mocks.post, default: { get: vi.fn() } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => mocks.auth }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => mocks.perm }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }), useRoute: () => ({ query: {} }) }));
vi.mock('@/composables/useLinkChipCounts', () => ({ useLinkChipCounts: () => ({ fetchLinkChipCounts: vi.fn(), countsFor: () => ({ fileCount: 0, imageCount: 0, contractCount: 0 }) }) }));
vi.mock('@/composables/useWorkflowStats', () => ({ useWorkflowStats: () => ({ stats: { value: null }, loading: { value: false } }) }));
vi.mock('@/api/voucher', async (orig) => ({ ...(await orig<typeof import('@/api/voucher')>()), listVouchers: mocks.listVouchers, batchPostVouchers: mocks.batchPost }));
vi.mock('@/api/grossMarginConfig', () => ({ listGrossMarginConfigs: mocks.listRedline, createGrossMarginConfig: vi.fn(), updateGrossMarginConfig: vi.fn(), deleteGrossMarginConfig: vi.fn() }));

import CostsPage from '../costs/index.vue';
import PaymentsPage from '../payments/list.vue';
import InvoicesPage from '../invoices/list.vue';
import VoucherListPage from '../voucher/list.vue';
import LedgerPage from '../inventory-ledger/index.vue';
import RedlinePage from '../gross-margin-redline/index.vue';
import ReportsPage from '../reports/index.vue';

const passthrough = (name: string) => defineComponent({ name, setup: (_p, { slots }) => () => h('div', slots.default?.()) });
const stubs = {
  ...nuxtUiStubs,
  UTooltip: passthrough('UTooltip'),
  UIcon: { template: '<i />' },
  USwitch: { template: '<span />' },
  WorkflowBar: { template: '<div />' },
  OrderPeekDrawer: { template: '<div />' },
  InvoicePdfDownload: { template: '<span />' },
  AiUploadHint: { template: '<span />' },
  LinkChipCell: { template: '<span />' },
};
const UUID = '5b8c1d3e-1111-4222-8333-944455556666';

beforeEach(() => {
  for (const m of [mocks.get, mocks.post, mocks.listVouchers, mocks.batchPost, mocks.listRedline]) m.mockReset();
  mocks.auth = reactive({ factoryId: 'F006' });
  mocks.perm = reactive({ canWrite: () => true, canAccess: () => true, canViewPrice: true });
  mocks.get.mockResolvedValue({ success: true, data: {} });
});

describe('cleanFinanceRemark / maskedAmount', () => {
  it('strips internal KEY_ID=value anchors, keeps user text, never leaks a uuid', () => {
    expect(cleanFinanceRemark('手工调整')).toBe('手工调整');
    expect(cleanFinanceRemark(null)).toBe('—');
    expect(cleanFinanceRemark(`SALES_ORDER_ID=${UUID};`)).toBe('—');
    expect(cleanFinanceRemark(`SHIPMENT_ID=${UUID}; 破损冲减`)).toBe('破损冲减');
    expect(cleanFinanceRemark(`REF=${UUID}; 备注`)).toBe('备注');
    expect(cleanFinanceRemark(`RECALL_EVENT_ID=2;PAYMENT_ID=${UUID}`)).toBe('—');
  });
  it('null is a dash, real zero stays zero', () => {
    expect(maskedAmount(null)).toBe('—');
    expect(maskedAmount(undefined)).toBe('—');
    expect(maskedAmount(0)).toBe('0.00');
    expect(maskedAmount(12.5, 4)).toBe('12.5000');
  });
});

describe('costs 交易记录', () => {
  const tx = [{ transactionNumber: 'TX-1', transactionType: 'AR_PAYMENT', counterpartyName: '客户甲', amount: 1200, balanceAfter: 5, remark: `SALES_ORDER_ID=${UUID};` }];
  const setup = () => mocks.get.mockImplementation(async (url: string) => (url.endsWith('/finance/overview')
    ? { success: true, data: { totalReceivable: 100, totalPayable: 40, scopeApplied: false } }
    : { success: true, data: { content: tx, totalElements: 1 } }));

  it('shows Chinese type, hides the internal remark, shows amount when permitted', async () => {
    setup();
    const w = mount(CostsPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('客户付款');
    expect(w.text()).not.toContain('AR_PAYMENT');
    expect(w.text()).not.toContain(UUID);
    expect(w.text()).not.toContain('SALES_ORDER_ID');
    expect(w.text()).toContain('¥1,200.00');
  });
  it('price-masked: no amount/balance column and no KPI money, not even a 0', async () => {
    mocks.perm.canViewPrice = false;
    setup();
    const w = mount(CostsPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('TX-1');
    expect(w.text()).not.toContain('1,200');
    expect(w.text()).not.toContain('应收总额');
    expect(w.text()).not.toContain('¥0.00');
    expect(w.findAll('th').map((t) => t.text())).not.toContain('金额');
  });
  // B646: 后端遮盖金额并带提示时 (无权限 / 平台账号跨厂), 净额不能按 0 - 0 算成 ¥0.00。
  it('B646: masked overview shows the notice and 按权限不显示, never a ¥0.00 net', async () => {
    const notice = '没有查看往来金额的权限';
    mocks.get.mockImplementation(async (url: string) => (url.endsWith('/finance/overview')
      ? { success: true, data: { arApAmountNotice: notice, totalReceivable: null, totalPayable: null,
        overdueReceivable: null, overduePayable: null, monthlyTransactionCount: 4 } }
      : { success: true, data: { content: [], totalElements: 0 } }));
    const w = mount(CostsPage, { global: { stubs } });
    await flushPromises();
    expect(w.get('[data-testid="costs-amount-denied"]').text()).toBe(notice);
    for (const id of ['kpi-receivable', 'kpi-payable', 'kpi-net']) {
      expect(w.get(`[data-testid="${id}"]`).text()).toContain('按权限不显示');
      expect(w.get(`[data-testid="${id}"]`).text()).not.toContain('¥');
    }
    expect(w.get('[data-testid="kpi-net"] .kpi-value').classes()).not.toContain('positive');
    expect(w.get('[data-testid="kpi-count"]').text()).toContain('4');
  });
  it('B646: net stays a real number when both sides are present (100 - 40)', async () => {
    setup();
    const w = mount(CostsPage, { global: { stubs } });
    await flushPromises();
    expect(w.get('[data-testid="kpi-net"]').text()).toContain('¥60.00');
    expect(w.find('[data-testid="costs-amount-denied"]').exists()).toBe(false);
  });
  it('overview missing: KPI shows a dash rather than 0', async () => {
    mocks.get.mockImplementation(async (url: string) => (url.endsWith('/finance/overview')
      ? { success: false, data: null }
      : { success: true, data: { content: [], totalElements: 0 } }));
    const w = mount(CostsPage, { global: { stubs } });
    await flushPromises();
    expect(w.get('[data-testid="kpi-receivable"]').text()).toContain('—');
    expect(w.get('[data-testid="kpi-receivable"]').text()).not.toContain('0.00');
    expect(w.find('[data-testid="costs-overview-error"]').exists()).toBe(true);
  });
});

describe('payments 收款', () => {
  const row = { id: 'p1', paymentNumber: 'PAY-1', customerName: '客户甲', amount: 300, paymentMethod: 'CREDIT', status: 'PENDING', paymentDate: '2026-11-01' };
  const setup = () => mocks.get.mockImplementation(async (url: string) => (url.endsWith('/finance/payments')
    ? { success: true, data: { content: [row], totalElements: 1 } }
    : { success: true, data: { content: [] } }));

  it('Chinese status + method, verify/reject buttons only for PENDING', async () => {
    setup();
    const w = mount(PaymentsPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('待核实');
    expect(w.text()).toContain('赊账');
    expect(w.text()).not.toMatch(/PENDING|CREDIT/);
    expect(w.find('[data-testid="payment-verify"]').exists()).toBe(true);
    expect(w.text()).toContain('¥300.00');
  });
  it('price-masked: amount column gone, create button gone', async () => {
    mocks.perm.canViewPrice = false;
    setup();
    const w = mount(PaymentsPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('PAY-1');
    expect(w.findAll('th').map((t) => t.text())).not.toContain('收款金额');
    expect(w.text()).not.toContain('300');
    expect(w.find('[data-testid="payment-create"]').exists()).toBe(false);
  });
  it('sales order is a dropdown (USelectMenu), not a typed id', async () => {
    setup();
    const w = mount(PaymentsPage, { global: { stubs } });
    await flushPromises();
    await w.get('[data-testid="payment-create"]').trigger('click');
    expect(w.findAllComponents({ name: 'USelectMenu' }).length).toBe(1);
  });
});

describe('invoices 开票', () => {
  const row = { id: 'i1', invoiceNumber: 'INV-1', customerName: '客户甲', totalAmount: 113, invoiceType: 'SPECIAL', status: 'REQUESTED', requestedAt: '2026-11-01 10:00' };
  const setup = () => mocks.get.mockImplementation(async (url: string) => (url.endsWith('/finance/invoices')
    ? { success: true, data: { content: [row], totalElements: 1 } }
    : { success: true, data: [] }));
  it('Chinese status/type; price-masked drops 价税合计', async () => {
    setup();
    let w = mount(InvoicesPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('增值税专票');
    expect(w.text()).toContain('待审核');
    expect(w.text()).not.toMatch(/SPECIAL|REQUESTED/);
    expect(w.text()).toContain('¥113.00');
    w.unmount();
    mocks.perm.canViewPrice = false;
    w = mount(InvoicesPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('INV-1');
    expect(w.findAll('th').map((t) => t.text())).not.toContain('价税合计');
    expect(w.text()).not.toContain('113');
  });
});

describe('voucher 凭证列表', () => {
  const v = { id: 'v1', voucherNumber: '记-001', voucherType: 'SALES_RECEIPT', voucherDate: '2026-11-01', totalDebit: 10, totalCredit: 10, sourceBusinessType: 'SALES_ORDER', status: 'DRAFT', createdAt: '2026-11-01' };
  it('masked totals cannot be posted individually or selected for batch posting', async () => {
    mocks.listVouchers.mockResolvedValue({ content: [{ ...v, totalDebit: null, totalCredit: null }], totalElements: 1 });
    const w = mount(VoucherListPage, { global: { stubs } });
    await flushPromises();
    expect(w.text().match(/按权限不显示/g)).toHaveLength(2);
    expect(w.find('[data-testid="voucher-select-row"]').exists()).toBe(false);
    expect(w.find('[data-testid="voucher-post"]').exists()).toBe(false);
    expect(w.get('[data-testid="voucher-batch-post"]').attributes('disabled')).toBeDefined();
  });
  it('source business type shows Chinese, not the enum code', async () => {
    mocks.listVouchers.mockResolvedValue({ content: [v], totalElements: 1 });
    const w = mount(VoucherListPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('销售订单');
    expect(w.text()).toContain('草稿');
    expect(w.text()).not.toMatch(/SALES_ORDER|SALES_RECEIPT|DRAFT/);
  });
  it('stocktake sources are Chinese and an unregistered source never leaks its English code', async () => {
    mocks.listVouchers.mockResolvedValue({ content: [
      { ...v, id: 'v2', voucherType: 'INVENTORY_STOCKTAKE', sourceBusinessType: 'INVENTORY_STOCKTAKE', createdAt: '2026-11-14T02:01:54.793128' },
      { ...v, id: 'v3', sourceBusinessType: 'SEMI_FINISHED_STOCKTAKE' },
      { ...v, id: 'v4', sourceBusinessType: 'BRAND_NEW_SOURCE' },
    ], totalElements: 3 });
    const w = mount(VoucherListPage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('库存盘点');
    expect(w.text()).not.toContain('.793128'); // 创建时间不外露原始 ISO 微秒串
    expect(w.text()).toContain('半成品盘点');
    expect(w.text()).toContain('其他业务');
    expect(w.text()).not.toMatch(/STOCKTAKE|BRAND_NEW_SOURCE|未知状态/);
  });
  it('batch failure detail shows the voucher number, never the voucher uuid', async () => {
    mocks.listVouchers.mockResolvedValue({ content: [v], totalElements: 1 });
    mocks.batchPost.mockResolvedValue({ total: 1, successCount: 0, failureCount: 1, results: [{ voucherId: UUID, voucherNumber: '记-001', success: false, skipped: false, message: '借贷不平' }] });
    const w = mount(VoucherListPage, { global: { stubs } });
    await flushPromises();
    // 桩的 UCheckbox 不发事件: 直接走组件事件
    w.findComponent('[data-testid="voucher-select-all"]').vm.$emit('update:modelValue', true);
    await flushPromises();
    await w.get('[data-testid="voucher-batch-post"]').trigger('click');
    await flushPromises();
    await w.get('[data-testid="sales-confirm-ok"]').trigger('click');
    await flushPromises();
    expect(mocks.batchPost).toHaveBeenCalledWith('F006', ['v1']);
    const failures = w.get('[data-testid="voucher-batch-failures"]').text();
    expect(failures).toContain('记-001');
    expect(failures).toContain('借贷不平');
    expect(w.text()).not.toContain(UUID);
  });
});

describe('inventory-ledger 进销存台账', () => {
  const lines = [
    { materialTypeId: 'm1', materialCode: 'M1', materialName: '牛肉', unit: 'kg', openingQty: 1, inboundQty: null, outboundProductionQty: 0, outboundSalesQty: 0, transferInQty: 0, transferOutQty: 0, adjustQty: 0, closingQty: 1,
      amountUnknown: false, openingAmount: 0, inboundAmount: null, outboundAmount: 5, adjustAmount: null, closingAmount: 7, movingAvgUnitPrice: null },
  ];
  it('material filter is a dropdown fed by the material archive (no typed UUID input)', async () => {
    mocks.get.mockResolvedValue({ success: true, data: [{ id: 'm1', name: '牛肉', code: 'M1' }] });
    const w = mount(LedgerPage, { global: { stubs } });
    await flushPromises();
    expect(mocks.get).toHaveBeenCalledWith('/F006/raw-material-types/active', expect.anything());
    const menu = w.findComponent({ name: 'USelectMenu' });
    expect((menu.props('items') as { label: string }[]).map((i) => i.label)).toEqual(['全部物料', '牛肉（M1）']);
    expect(w.html()).not.toContain('物料类型 ID');
  });
  it('null amounts are a masked dash (with tooltip), a real 0 amount stays 0.00', async () => {
    mocks.get.mockImplementation(async (url: string) => (url.endsWith('/inventory/ledger')
      ? { success: true, data: { startDate: '2026-11-01', endDate: '2026-11-17', lines } }
      : { success: true, data: [] }));
    const w = mount(LedgerPage, { global: { stubs } });
    await flushPromises();
    await w.get('[data-testid="ledger-start"]').setValue('2026-11-01');
    await w.get('[data-testid="ledger-end"]').setValue('2026-11-17');
    await w.get('[data-testid="ledger-query"]').trigger('click');
    await flushPromises();
    const cells = w.findAll('tbody td').map((t) => t.text());
    expect(cells).toContain('0.00');      // 期初金额 = 真实 0
    expect(cells).toContain('7.00');      // 期末金额
    expect(cells).toContain('5.00');      // 出库金额
    expect(w.findAll('[data-testid="ledger-masked"]').length).toBe(3); // 入库金额 / 调整金额 / 移动均价 为 null
    expect(cells).toContain('—');
    const absent = w.findAll('[data-testid="ledger-masked"]');
    expect(absent.map((c) => c.attributes('data-amount-state'))).toEqual(['absent', 'absent', 'absent']);
    expect(absent.every((c) => !c.attributes('title'))).toBe(true);
    expect(w.html()).not.toContain('需要财务权限');
  });
  it.each([
    [false, 'masked', '需要财务权限查看金额', true],
    [true, 'unresolved', '可能缺少单价', undefined],
    [true, 'unknown', '金额未知', true],
  ] as const)('all-null amount row: canViewPrice=%s → %s tooltip', async (canViewPrice, state, tip, amountUnknown) => {
    mocks.perm = reactive({ canWrite: () => true, canAccess: () => true, canViewPrice });
    const allNull = [{ ...lines[0], amountUnknown, openingAmountUnknown: true, inboundAmountUnknown: true,
      openingAmount: null, outboundAmount: null, closingAmount: null }];
    mocks.get.mockImplementation(async (url: string) => (url.endsWith('/inventory/ledger')
      ? { success: true, data: { startDate: '2026-11-01', endDate: '2026-11-17', lines: allNull } }
      : { success: true, data: [] }));
    const w = mount(LedgerPage, { global: { stubs } });
    await flushPromises();
    await w.get('[data-testid="ledger-start"]').setValue('2026-11-01');
    await w.get('[data-testid="ledger-end"]').setValue('2026-11-17');
    await w.get('[data-testid="ledger-query"]').trigger('click');
    await flushPromises();
    const masked = w.findAll('[data-testid="ledger-masked"]');
    expect(masked.length).toBe(6);
    expect(masked.map((c) => c.attributes('data-amount-state'))).toEqual(
      [state, state, state, state === 'unknown' ? 'absent' : state, state, state]);
    expect(masked.every((c) => c.text() === '—')).toBe(true);
    expect(masked[0].attributes('title')).toContain(tip);
  });
  it('isolates an invalid reversal across quantity, price and amount cells in all locales', async () => {
    const bad = { ...lines[0], materialTypeId: 'm2', materialCode: 'M2', quantityUnknown: true,
      amountUnknown: true, unknownReason: 'INVALID_SETTLEMENT_REVERSAL' };
    mocks.get.mockImplementation(async (url: string) => (url.endsWith('/inventory/ledger')
      ? { success: true, data: { lines: [bad, ...lines] } }
      : { success: true, data: [] }));
    const w = mount(LedgerPage, { global: { stubs } });
    await flushPromises();
    await w.get('[data-testid="ledger-start"]').setValue('2026-11-01');
    await w.get('[data-testid="ledger-end"]').setValue('2026-11-17');
    await w.get('[data-testid="ledger-query"]').trigger('click');
    await flushPromises();
    try {
      await loadLocaleModule('warehouse');
      for (const [locale, reason] of [['zh-CN', '结算撤回'], ['en-US', 'settlement reversal'],
        ['it-IT', 'storno della liquidazione']] as const) {
        setExplicitLocale(locale);
        await whenLocaleReady();
        await flushPromises();
        const [unknown, normal] = w.findAll('tbody tr');
        const cells = unknown.findAll('[data-testid="ledger-unknown"]');
        expect(cells).toHaveLength(14);
        expect(cells.every(cell => cell.text() === '—' && cell.attributes('title')?.includes(reason))).toBe(true);
        expect(normal.text()).toContain('7.00');
      }
    } finally {
      setExplicitLocale();
      await whenLocaleReady();
    }
  });

  it('shows customer quantities alongside physical totals and explains the amount basis', async () => {
    const customerMeasures = {
      customerOpeningQty: 0, customerSuppliedInboundQty: 12, customerOutboundProductionQty: 3,
      customerOutboundSalesQty: 4, customerTransferInQty: 5, customerTransferOutQty: 6,
      customerStocktakeProfitQty: 7, customerStocktakeLossQty: 8, customerSampleConsumptionQty: 1,
      customerClosingQty: 2,
    };
    const unavailableRows = [
      ['OWNERSHIP_UNRESOLVED', '客户归属无法确认'],
      ['NEGATIVE_OWN_STOCK', '工厂自有库存出现负数'],
      ['LEGACY_OWNERSHIP_UNKNOWN', '历史库存归属缺失'],
      ['INVALID_SETTLEMENT_REVERSAL', '结算撤回'],
    ] as const;
    const rows = [{ ...lines[0], ...customerMeasures, closingQty: 10 }, { ...lines[0], materialCode: 'M2' },
      { ...lines[0], materialCode: 'M3', customerSuppliedInboundQty: 0 },
      ...unavailableRows.map(([unknownReason], i) => ({
        ...lines[0], materialCode: `U${i}`, quantityUnknown: true, unknownReason,
      }))];
    mocks.get.mockImplementation(async (url: string) => (url.endsWith('/inventory/ledger')
      ? { success: true, data: { lines: rows } }
      : { success: true, data: [] }));
    const w = mount(LedgerPage, { global: { stubs } });
    await flushPromises();
    await w.get('[data-testid="ledger-start"]').setValue('2026-11-01');
    await w.get('[data-testid="ledger-end"]').setValue('2026-11-17');
    await w.get('[data-testid="ledger-query"]').trigger('click');
    await flushPromises();
    expect(w.get('[data-testid="ledger-own-amount-note"]').text()).toContain('仅按工厂自有库存核算');
    const headers = w.findAll('th').map(cell => cell.text());
    expect(headers.slice(-10)).toEqual(['客户期初', '客户来料入库', '客户生产领用', '客户销售出库', '客户调入',
      '客户调出', '客户盘盈', '客户盘亏', '客户抽样消耗', '客户期末']);
    const [known, missing, zero, ...unknown] = w.findAll('tbody tr');
    expect(zero.findAll('td')[headers.indexOf('客户来料入库')].text()).toBe('0.000000');
    expect(known.findAll('td')[headers.indexOf('期末数量')].text()).toBe('10.000000');
    expect(known.findAll('td').slice(-10).map(cell => cell.text())).toEqual(
      Object.values(customerMeasures).map(value => value.toFixed(6)));
    expect(missing.findAll('td').slice(-10).map(cell => cell.text())).toEqual(Array(10).fill('—'));
    for (const [i, [, reason]] of unavailableRows.entries()) {
      const cells = unknown[i].findAll('td');
      for (const cell of [...cells.slice(-10), cells[headers.indexOf('期末数量')], cells[headers.indexOf('期末金额')]]) {
        expect(cell.text()).toBe('—');
        expect(cell.get('span').attributes('title')).toContain(reason);
      }
    }
  });

  it('shows incomplete history and clears prior ledger rows', async () => {
    let calls = 0;
    mocks.get.mockImplementation(async (url: string) => {
      if (!url.endsWith('/inventory/ledger')) return { success: true, data: [] };
      if (++calls === 1) return { success: true, data: { startDate: '2026-11-01', endDate: '2026-11-17', lines } };
      throw new Error('该期间存在无法可靠重建的历史调拨，台账结果不完整');
    });
    const w = mount(LedgerPage, { global: { stubs } });
    await flushPromises();
    await w.get('[data-testid="ledger-start"]').setValue('2026-11-01');
    await w.get('[data-testid="ledger-end"]').setValue('2026-11-17');
    await w.get('[data-testid="ledger-query"]').trigger('click');
    await flushPromises();
    expect(w.text()).toContain('牛肉');
    await w.get('[data-testid="ledger-query"]').trigger('click');
    await flushPromises();
    expect(w.get('[data-testid="ledger-error"]').text()).toContain('台账结果不完整');
    expect(w.findAll('tbody td').map(cell => cell.text())).not.toContain('牛肉');
  });
  it('scopes the ledger query to the chosen warehouse and distinguishes missing safety stock', async () => {
    mocks.get.mockImplementation(async (url: string, options?: { params?: { warehouseId?: string } }) => {
      if (url.endsWith('/factory/warehouses')) {
        return { success: true, data: [{ id: 'wh-a', name: '原料仓', code: 'A' }] };
      }
      if (!url.endsWith('/inventory/ledger')) return { success: true, data: [] };
      const warehouseStock = options?.params?.warehouseId
        ? { staleDays: 40, stale: true, lastOutboundDate: '2026-10-01', availableQty: 1, inTransitQty: 0,
          safetyStock: null, suggestedRestockQty: null }
        : undefined;
      return { success: true, data: { startDate: '2026-11-01', endDate: '2026-11-17',
        lines: [{ ...lines[0], warehouseStock }] } };
    });
    const w = mount(LedgerPage, { global: { stubs } });
    await flushPromises();
    const warehouse = w.findAllComponents({ name: 'USelectMenu' })[1];
    warehouse.vm.$emit('update:modelValue', 'wh-a');
    await w.get('[data-testid="ledger-start"]').setValue('2026-11-01');
    await w.get('[data-testid="ledger-end"]').setValue('2026-11-17');
    await w.get('[data-testid="ledger-query"]').trigger('click');
    await flushPromises();
    expect(mocks.get).toHaveBeenCalledWith('/F006/inventory/ledger',
      { params: { startDate: '2026-11-01', endDate: '2026-11-17', warehouseId: 'wh-a' } });
    expect(w.get('[data-testid="ledger-loaded-warehouse"]').text()).toBe('原料仓（A）');
    expect(w.text()).toContain('至少 40 天');
    expect(w.findAll('tbody td').map(cell => cell.text())).toContain('未配置安全库存');
    try {
      await loadLocaleModule('warehouse');
      for (const [locale, wholeFactory, restock, safetyStock] of [
        ['en-US', 'Entire factory', 'Replenishment recommendation', 'Safety stock is not configured'],
        ['it-IT', 'Intero stabilimento', 'Raccomandazione di riapprovvigionamento', 'Scorta di sicurezza non configurata'],
      ] as const) {
        setExplicitLocale(locale);
        await whenLocaleReady();
        await flushPromises();
        expect(warehouse.props('items')).toContainEqual({ value: '__ALL_WAREHOUSES__', label: wholeFactory });
        expect(w.get('[data-testid="ledger-loaded-warehouse"]').text()).toBe('原料仓 (A)');
        expect(w.findAll('th').map(cell => cell.text())).toContain(restock);
        expect(w.findAll('tbody td').map(cell => cell.text())).toContain(safetyStock);
      }
    } finally {
      setExplicitLocale();
      await whenLocaleReady();
      await flushPromises();
    }
    warehouse.vm.$emit('update:modelValue', '__ALL_WAREHOUSES__');
    await w.get('[data-testid="ledger-query"]').trigger('click');
    await flushPromises();
    expect(mocks.get).toHaveBeenLastCalledWith('/F006/inventory/ledger',
      { params: { startDate: '2026-11-01', endDate: '2026-11-17' } });
    expect(w.findAll('th').map(cell => cell.text())).not.toContain('补货建议');
  });
});

describe('gross-margin-redline', () => {
  it('a product that is not in the active list never leaks its internal id', async () => {
    mocks.get.mockResolvedValue({ success: true, data: [] });
    mocks.listRedline.mockResolvedValue({ success: true, data: [{ id: 'c1', productTypeId: UUID, targetGrossMargin: 0.3, isActive: true, description: null, createdAt: '2026-11-01' }] });
    const w = mount(RedlinePage, { global: { stubs } });
    await flushPromises();
    expect(w.text()).toContain('30%');
    expect(w.text()).not.toContain(UUID);
    expect(w.text()).toContain('未知产品');
  });
});

describe('reports 财务分析', () => {
  it('shows the uploaded data basis in the gross profit description', async () => {
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    expect(w.get('[data-testid="reports-data-description"]').attributes('description'))
      .toContain('销售收入减去销售成本（按上传数据）');
  });

  it('without price permission: no money at all, just the permission notice', async () => {
    mocks.perm.canViewPrice = false;
    mocks.get.mockResolvedValue({ success: true, data: { metrics: [], trendChart: { data: [{ period: '2026-11', revenue: 99, cost: 1, grossProfit: 98, grossMargin: 1 }] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    expect(w.find('[data-testid="reports-no-permission"]').exists()).toBe(true);
    expect(w.find('[data-testid="reports-stat-cards"]').exists()).toBe(false);
    expect(w.text()).not.toContain('99');
  });
  it('a missing 毛利润 metric is a dash, not 0.00', async () => {
    mocks.get.mockResolvedValue({ success: true, data: { metrics: [], trendChart: { data: [{ period: '2026-11', revenue: 100, cost: 40, grossProfit: 60, grossMargin: 60 }] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    const cards = w.get('[data-testid="reports-stat-cards"]').text();
    expect(cards).toContain('100.00');
    expect(cards).toMatch(/毛利润\s*—/);
  });

  // 2026-11-17 F006 实测: 趋势点没有 revenue/cost, metrics 却给了毛利 29706.35、毛利率 100
  // → 页面显示「总收入 0 / 总成本 0 / 毛利 29,706 / 利润率 100%」自相矛盾。
  const f006Metrics = [
    { metricCode: 'GROSS_PROFIT', metricName: '毛利额', value: 29706.35 },
    { metricCode: 'GROSS_MARGIN', metricName: '毛利率', value: 100 },
  ];
  it('F006 prod shape (trend without revenue/cost): no 0 totals and no 100% margin', async () => {
    mocks.get.mockResolvedValue({ success: true, data: { metrics: f006Metrics, trendChart: { data: [
      { period: '2026-10', grossProfit: 21872.88, netProfit: 15311.02, grossMargin: 100 },
      { period: '2026-11', grossProfit: 7833.47, netProfit: 5483.43, grossMargin: 100 },
    ] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    const cards = w.get('[data-testid="reports-stat-cards"]').text();
    expect(cards).toMatch(/总收入\s*—/);
    expect(cards).toMatch(/总成本\s*—/);
    expect(cards).toMatch(/毛利润\s*—/);
    expect(cards).toMatch(/利润率\s*—/);
    expect(cards).not.toContain('0.00');
    expect(cards).not.toContain('100.0');
  });
  it('sales revenue known but cost missing: real revenue, cost/profit/margin dashed, reason shown', async () => {
    mocks.get.mockResolvedValue({ success: true, data: {
      metrics: [{ metricCode: 'GROSS_PROFIT', value: null }, { metricCode: 'GROSS_MARGIN', value: null }],
      trendChart: { data: [
        { period: '2026-10', revenue: 21872.88, cost: null, grossProfit: null, netProfit: null, grossMargin: null },
        { period: '2026-11', revenue: 7833.47, cost: null, grossProfit: null, netProfit: null, grossMargin: null },
      ] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    const cards = w.get('[data-testid="reports-stat-cards"]').text();
    expect(cards).toContain('29,706.35');
    expect(cards).toMatch(/总成本\s*—/);
    expect(cards).toMatch(/毛利润\s*—/);
    expect(cards).toMatch(/利润率\s*—/);
    expect(w.find('[data-testid="reports-cost-missing"]').exists()).toBe(true);
  });
  it('even if backend still sends a margin, it is hidden while cost is missing (one 口径)', async () => {
    mocks.get.mockResolvedValue({ success: true, data: { metrics: f006Metrics, trendChart: { data: [
      { period: '2026-10', revenue: 29706.35, cost: null, grossProfit: null, grossMargin: null },
    ] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    const cards = w.get('[data-testid="reports-stat-cards"]').text();
    expect(cards).toMatch(/毛利润\s*—/);
    expect(cards).toMatch(/利润率\s*—/);
  });
  it('positive control: complete data → revenue - cost = profit, margin shown, no cost-missing notice', async () => {
    mocks.get.mockResolvedValue({ success: true, data: {
      metrics: [{ metricCode: 'GROSS_PROFIT', value: 5000 }, { metricCode: 'GROSS_MARGIN', value: 33.33 }],
      trendChart: { data: [
        { period: '2026-10', revenue: 10000, cost: 7000, grossProfit: 3000, grossMargin: 30 },
        { period: '2026-11', revenue: 5000, cost: 3000, grossProfit: 2000, grossMargin: 40 },
      ] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    const cards = w.get('[data-testid="reports-stat-cards"]').text();
    expect(cards).toMatch(/总收入\s*15,000\.00/);
    expect(cards).toMatch(/总成本\s*10,000\.00/);
    expect(cards).toMatch(/毛利润\s*5,000\.00/);
    expect(cards).toMatch(/利润率\s*33\.3/);
    expect(w.find('[data-testid="reports-cost-missing"]').exists()).toBe(false);
  });

  // PR #1809 复审 H1: 10 月有成本构成, 11 月缺成本 → 总成本未知; 占比曾按 `totalCost ?? 1` 除以 1 = 5000000.0%
  it('cost share is a dash (no millions of %) when total cost is unknown but a cost structure exists', async () => {
    mocks.get.mockResolvedValue({ success: true, data: {
      metrics: [{ metricCode: 'GROSS_PROFIT', value: null }, { metricCode: 'GROSS_MARGIN', value: null }],
      trendChart: { data: [
        { period: '2026-10', revenue: 80000, cost: 50000, grossProfit: 30000, grossMargin: 37.5 },
        { period: '2026-11', revenue: 20000, cost: null, grossProfit: null, grossMargin: null },
      ] },
      structureChart: { data: [{ category: '原材料', value: 50000, percentage: 100 }] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    const table = w.get('[data-testid="reports-cost-table"]').text();
    expect(table).toContain('50,000.00');
    expect(table).not.toMatch(/\d{4,}\.\d%/);
    expect(table).not.toContain('5000000');
    expect(w.findAll('[data-testid="reports-cost-share-missing"]').length).toBe(4);
    expect(w.find('[data-testid="reports-cost-missing"]').exists()).toBe(true);
  });
  // 复审 2 轮低2: 只录了原材料 50,000、总成本 120,000 → 原材料占 41.7%, 差额 70,000 进「未拆分」(58.3%),
  // 不是「原材料占 100%」
  it('cost share uses total cost as denominator and shows the unallocated remainder', async () => {
    mocks.get.mockResolvedValue({ success: true, data: {
      metrics: [{ metricCode: 'GROSS_PROFIT', value: 80000 }, { metricCode: 'GROSS_MARGIN', value: 40 }],
      trendChart: { data: [{ period: '2026-10', revenue: 200000, cost: 120000, grossProfit: 80000, grossMargin: 40 }] },
      structureChart: { data: [{ category: '原材料', value: 50000 }] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    const table = w.get('[data-testid="reports-cost-table"]').text();
    expect(table).toMatch(/原材料成本\s*50,000\.00\s*41\.7%/);
    expect(table).toMatch(/未拆分\s*70,000\.00\s*58\.3%/);
    expect(table).not.toContain('100.0%');
  });
  // 复审低 2 / M2: 只有成本没有收入的期 → 不计入合计, 有提示; 合计 收入 - 成本 == 毛利
  it('a period with cost but no revenue is left out of the totals and explained', async () => {
    mocks.get.mockResolvedValue({ success: true, data: {
      metrics: [{ metricCode: 'GROSS_PROFIT', value: 4000 }, { metricCode: 'GROSS_MARGIN', value: 40 }],
      trendChart: { data: [
        { period: '2026-10', revenue: 10000, cost: 6000, grossProfit: 4000, grossMargin: 40 },
        { period: '2026-11', revenue: null, cost: 500, grossProfit: null, grossMargin: null },
      ] } } });
    const w = mount(ReportsPage, { global: { stubs } });
    await flushPromises();
    const cards = w.get('[data-testid="reports-stat-cards"]').text();
    expect(cards).toMatch(/总收入\s*10,000\.00/);
    expect(cards).toMatch(/总成本\s*6,000\.00/);
    expect(cards).toMatch(/毛利润\s*4,000\.00/);
    expect(cards).toMatch(/利润率\s*40\.0/);
    expect(w.get('[data-testid="reports-revenue-missing"]').attributes('title') ?? w.get('[data-testid="reports-revenue-missing"]').text()).toContain('2026-11');
  });
});
