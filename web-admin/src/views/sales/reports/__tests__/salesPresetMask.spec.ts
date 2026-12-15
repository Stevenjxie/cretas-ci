import { describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import Daily from '../daily.vue';
import Monthly from '../monthly.vue';
import Yearly from '../yearly.vue';
import Product from '../product-rank.vue';
import Customer from '../customer-rank.vue';
import Salesperson from '../salesperson-performance.vue';
import Regional from '../regional-comparison.vue';
import Growth from '../growth-rate.vue';
import Gross from '../gross-margin.vue';

const fetchReport = vi.hoisted(() => vi.fn());
vi.mock('@/api/smartbi/common', () => ({ pythonFetch: fetchReport, getFactoryId: () => 'F006' }));

const stubs = {
  ...nuxtPilotStubs,
  ElTable: { props: ['data'], provide(this: { data: object[] }) { return { rows: this.data }; }, template: '<div><slot /></div>' },
  ElTableColumn: {
    inject: ['rows'], props: ['prop'],
    template: '<div><div class="cell" v-for="row in rows"><slot :row="row">{{ row[prop] }}</slot></div></div>',
  },
  ElAlert: { props: ['title'], template: '<div>{{ title }}<slot /></div>' },
  ElCard: { template: '<div><slot /></div>' },
  ElTag: { template: '<span><slot /></span>' },
  ElTooltip: { template: '<span><slot /></span>' },
  ElRadioGroup: true, ElRadioButton: true, ElDatePicker: true, ElButton: true,
};

it('shows pending shipments instead of claiming there is no cost', async () => {
  const gross = reports(false).gross;
  const pending = { costStatus: 'COST_PENDING', pendingProductionCostCount: 2,
    cost: null, grossProfit: null, marginRate: null, costCoverage: 0.5 };
  fetchReport.mockResolvedValueOnce({ success: true, data: {
    ...gross, summary: { ...gross.summary, ...pending }, rank: [{ ...gross.rank[0], ...pending }],
  } });
  const wrapper = mount(Gross, { global: { stubs } });
  await flushPromises();
  expect(wrapper.text()).toContain('2 条发货明细成本待补');
  expect(wrapper.text()).not.toContain('无成本');
});

// B707 test_dashboard_price_projection.py presets and test_product_rank_checks_configured_price.
// Other endpoints use the corresponding sales_preset.py response fields.
function reports(mask: boolean) {
  const amount = (n: number) => mask ? null : n;
  const tax = { revenue: amount(98765), taxableAmount: amount(98765), taxAmount: amount(0), totalAmountWithTax: amount(98765) };
  const orders = { ...tax, orderCount: 4 };
  const paid = amount(55555);
  const payments = { ...orders, paid, unpaid: amount(43210) };
  const product = { rank: 1, productTypeId: 'p1', productName: '海盐 500g', totalQty: 8, unit: '袋', orderCount: 4 };
  const date = '2026-11-05';
  const yearMonth = '2026-11';
  const range = { startDate: '2026-11-01', endDate: date };
  const summary = { orderCount: 4, totalAmountWithTax: tax.totalAmountWithTax };
  const share = amount(1);
  const region = { ...orders, customerCount: 2, share, lastYearAmountWithTax: amount(0), yoyRate: null };
  const missing = { ...region, orderCount: 0, customerCount: 0 };
  const margin = { revenue: amount(98765), costedRevenue: amount(98765), cost: amount(55555),
    grossProfit: amount(43210), marginRate: amount(43210 / 98765), costCoverage: amount(1) };
  return {
    daily: { ...payments, date },
    monthly: { ...payments, yearMonth, daily: [{ ...orders, date }] },
    yearly: { ...orders, paid, year: 2026, monthly: [{ ...orders, month: 11 }] },
    product: { ...range, rank: [{ ...product, ...tax, taxAmount: amount(123), totalAmountWithTax: amount(98888) }] },
    customer: { ...range, rank: [{ ...orders, rank: 1, customerId: 'c1', customerName: '客户甲', paid }] },
    salesperson: { ...range, summary: { ...summary, assignedOrderCount: 4 },
      rank: [{ ...payments, rank: 1, salespersonId: 1, salespersonName: '李明', customerCount: 2, share }],
      unassigned: { ...tax, orderCount: 0, share: amount(0) } },
    regional: { ...range, level: 'province', lastYearStartDate: '2025-11-01', lastYearEndDate: '2025-11-05',
      regions: [{ ...region, rank: 1, region: '上海', label: '上海' }], noAddress: missing, unrecognized: missing,
      summary: { ...summary, recognizedShare: share } },
    growth: { endMonth: yearMonth, months: [{ ...orders, yearMonth, prevMonthAmountWithTax: amount(98765),
      lastYearAmountWithTax: amount(0), momRate: amount(0), yoyRate: null, isPartial: false }] },
    gross: { ...range, order: 'desc', summary: { ...margin, productCount: 1, costedProductCount: 1 },
      rank: [{ ...product, ...margin, lineCount: 4, costedLineCount: 4 }] },
  };
}

const cases = [
  ['daily', Daily, '4', 1], ['monthly', Monthly, '4', 1], ['yearly', Yearly, '4', 1],
  ['product', Product, '海盐 500g', 5], ['customer', Customer, '客户甲', 4],
  ['salesperson', Salesperson, '李明', 6], ['regional', Regional, '上海', 5],
  ['growth', Growth, '2026-11', 5], ['gross', Gross, '海盐 500g', 10],
] as const;

for (const [name, component, retained, cells] of cases) {
  describe(name, () => {
    async function show(mask: boolean, flag: boolean) {
      fetchReport.mockResolvedValueOnce({ success: true, message: 'ok',
        data: { ...reports(mask)[name], ...(flag && { amountsHidden: true }) } });
      const wrapper = mount(component as never, { global: { stubs, directives: { loading: {} } } });
      await flushPromises();
      const text = wrapper.text();
      if (mask || flag) {
        const values = wrapper.findAll('td, .cell, .value').map(cell => cell.text());
        expect(values).not.toContain('0');
        if (['product', 'customer', 'regional', 'salesperson', 'gross'].includes(name)) {
          expect(values).toContain('1');
        }
      }
      wrapper.unmount();
      return text;
    }

    it.each([[true, true], [true, false], [false, true]])('protects nulls=%s flag=%s', async (mask, flag) => {
      const text = await show(mask, flag);
      expect(text).not.toMatch(/¥|NaN|\d+\.\d%/);
      expect(text.match(/当前权限下不显示金额/g)).toHaveLength(1);
      expect(text).toContain(retained);
      expect(text.match(/按权限不显示/g)).toHaveLength(cells);
      if (name === 'product') expect(text).toContain('8 袋');
    });

    it('keeps authorized values', async () => {
      const text = await show(false, false);
      expect(text).toContain('¥ 98,765.00');
      expect(text).not.toContain('权限下不显示');
      if (name === 'product') {
        expect(text).toContain('¥ 12,345.63');
        expect(text).toContain('¥ 12,361.00');
      }
      if (name === 'growth') expect(text).toContain('0.0%');
      if (name === 'salesperson' || name === 'regional') expect(text).toContain('100.0%');
    });
  });
}

// Cost secrecy (sales_preset.py gross_margin scope.is_unavailable) nulls only the cost
// columns. A reader with price access must still see revenue, not the price notice.
describe('gross cost scope', () => {
  it('keeps revenue when only cost columns are unavailable', async () => {
    const data = reports(false).gross;
    const costless = { costedRevenue: null, cost: null, grossProfit: null, marginRate: null, costCoverage: null };
    fetchReport.mockResolvedValueOnce({ success: true, message: 'ok', data: { ...data,
      summary: { ...data.summary, ...costless, costScope: { hidden: true } },
      rank: data.rank.map(row => ({ ...row, ...costless })) } });
    const wrapper = mount(Gross as never, { global: { stubs, directives: { loading: {} } } });
    await flushPromises();
    const text = wrapper.text();
    wrapper.unmount();
    expect(text).toContain('¥ 98,765.00');
    expect(text).not.toContain('权限下不显示金额');
  });
});
