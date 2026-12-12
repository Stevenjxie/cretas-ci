import { flushPromises, mount } from '@vue/test-utils';
import { defineComponent, h } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import pageSource from '../index.vue?raw';
import chartSource from '../PlatformDashboardChart.vue?raw';
import apiSource from '@/api/platformCustomerDashboard.ts?raw';
import zhCN from '@/locales/zh-CN/smartbi.json';
import enUS from '@/locales/en-US/smartbi.json';
import itIT from '@/locales/it-IT/smartbi.json';
import { buildCustomerDashboardView, toChartView } from '../customerDashboardView';

const api = vi.hoisted(() => ({
  listPlatformFactories: vi.fn(),
  getCustomerDashboard: vi.fn(),
}));
vi.mock('@/api/platformFactoryMenus', () => ({ listPlatformFactories: api.listPlatformFactories }));
vi.mock('@/api/platformCustomerDashboard', () => ({ getCustomerDashboard: api.getCustomerDashboard }));
// The chart draws on a canvas through echarts, which jsdom cannot load; the table under it carries the numbers.
vi.mock('../PlatformDashboardChart.vue', () => ({ default: { name: 'PlatformDashboardChart', render: () => null } }));

import CustomerDashboard from '../index.vue';

/** The row shapes the server produces: department names are the keys of the trend rows. */
function payload(department = 6411.01) {
  return {
    period: 'month',
    startDate: '2026-12-01',
    endDate: '2026-12-11',
    sales: {
      kpiCards: [{ key: 'total_revenue', title: '总营收', value: '7833.47', rawValue: 7833.47, unit: '元' }],
      charts: {
        department_trend: {
          chartType: 'LINE', title: '部门销售趋势对比', xAxisField: 'period', yAxisField: 'amount', seriesField: 'department',
          data: [{ period: '2026-W49', 华北部: department, 华南部: 3120.5 }],
        },
      },
      rankings: { department: [{ rank: 1, name: '华北部', value: 14321.07 }] },
    },
    finance: {
      charts: {
        成本结构分析: {
          chartType: 'PIE', title: '成本结构分析', xAxisField: 'name', yAxisField: 'value',
          data: [{ name: '原材料', value: 4101.11 }, { name: '原料采购', value: null }],
        },
      },
    },
    // The page must not render this section even if a response carried it.
    procurement: { kpiCards: [{ key: 'procurement_total', title: '采购总额', value: '975311.53', rawValue: 975311.53 }] },
    regionRanking: [{ rank: 1, name: '华北', value: 2727.45 }],
  };
}

const passThrough = (tag: string) => defineComponent({
  inheritAttrs: false,
  setup(_, { slots, attrs }) {
    return () => h(tag, { 'data-testid': attrs['data-testid'] }, [slots.header?.(), slots.default?.()]);
  },
});
const withText = (prop: 'title' | 'description') => defineComponent({
  inheritAttrs: false,
  props: { title: String, description: String },
  setup(props, { attrs }) {
    return () => h('div', { 'data-testid': attrs['data-testid'] }, props[prop]);
  },
});
const optionStub = defineComponent({
  props: { label: String, value: String },
  setup(props) { return () => h('span', { class: 'factory-option' }, props.label); },
});
const buttonStub = defineComponent({
  inheritAttrs: false,
  emits: ['click'],
  setup(_, { slots, attrs, emit }) {
    return () => h('button', { type: 'button', 'data-testid': attrs['data-testid'], onClick: () => emit('click') }, slots.default?.());
  },
});

function mountPage() {
  return mount(CustomerDashboard, { global: { stubs: {
    'el-tag': passThrough('span'),
    'el-select': passThrough('div'),
    'el-option': optionStub,
    'el-radio-group': passThrough('div'),
    'el-radio-button': passThrough('span'),
    'el-button': buttonStub,
    'el-alert': withText('title'),
    'el-empty': withText('description'),
    'el-skeleton': true,
    'el-card': passThrough('div'),
    PlatformDashboardChart: true,
  } } });
}

type PageState = { selectedFactoryId: string; period: string };
const state = (wrapper: ReturnType<typeof mountPage>) => wrapper.vm as unknown as PageState;

describe('platform customer dashboard page', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    api.listPlatformFactories.mockResolvedValue([
      { id: 'F006', name: '六号厂', isActive: true },
      { id: 'F007', name: '七号厂', isActive: true },
    ]);
    api.getCustomerDashboard.mockResolvedValue({ success: true, data: payload() });
  });

  it('lists the factories and reads nothing until one is picked', async () => {
    const wrapper = mountPage();
    await flushPromises();
    expect(wrapper.findAll('.factory-option').map((option) => option.text())).toEqual(['六号厂 · F006', '七号厂 · F007']);
    expect(wrapper.find('[data-testid="pick-factory"]').text()).toBe(zhCN['smartbi.platformDashboard.pickFactory']);
    expect(api.getCustomerDashboard).not.toHaveBeenCalled();
    expect(wrapper.find('[data-testid="read-only-tag"]').text()).toBe(zhCN['smartbi.platformDashboard.readOnly']);
  });

  it('shows the chosen factory dashboard with the department chart and its amounts', async () => {
    const wrapper = mountPage();
    await flushPromises();
    state(wrapper).selectedFactoryId = 'F006';
    await flushPromises();

    expect(api.getCustomerDashboard).toHaveBeenCalledTimes(1);
    expect(api.getCustomerDashboard).toHaveBeenCalledWith('F006', 'month');
    const department = wrapper.find('[data-testid="chart-department_trend"]');
    expect(department.text()).toContain('部门销售趋势对比');
    expect(department.findAll('thead th').map((cell) => cell.text())).toEqual([
      zhCN['smartbi.platformDashboard.table.item'], '华北部', '华南部']);
    expect(department.findAll('tbody td').map((cell) => cell.text())).toEqual(['6,411.01', '3,120.5']);
    expect(wrapper.find('[data-testid="kpi-total_revenue"]').text()).toContain('7833.47');
    expect(wrapper.find('[data-testid="ranking-sales-department"]').text()).toContain('14,321.07');
    expect(wrapper.find('[data-testid="ranking-overall-region"]').text()).toContain('2,727.45');
    expect(wrapper.find('[data-testid="dashboard-context"]').text()).toContain('六号厂');
    expect(wrapper.find('[data-testid="dashboard-context"]').text()).toContain(zhCN['smartbi.platformDashboard.purchaseNote']);
  });

  it('never renders the procurement section and shows a withheld cell as not shown, not as 0', async () => {
    const wrapper = mountPage();
    await flushPromises();
    state(wrapper).selectedFactoryId = 'F006';
    await flushPromises();

    // The page did render amounts: without this the absences below would prove nothing.
    expect(wrapper.text()).toContain('4,101.11');
    expect(wrapper.text()).not.toContain('975311.53');
    expect(wrapper.text()).not.toContain('975,311.53');
    expect(wrapper.text()).not.toContain('采购总额');
    expect(wrapper.find('[data-testid="section-procurement"]').exists()).toBe(false);
    const cost = wrapper.find('[data-testid="chart-成本结构分析"]');
    expect(cost.findAll('tbody td').map((cell) => cell.text())).toEqual([
      '4,101.11', zhCN['smartbi.platformDashboard.notShown']]);
  });

  it('renders the cost structure block of the same response, and nothing when the block is absent', async () => {
    api.getCustomerDashboard.mockResolvedValueOnce({ success: true, data: { ...payload(), costStructure: {
      materialCost: 5300.5, laborCost: 2000.7, overheadCost: 800.9, totalCost: 8102.1, available: true,
    } } });
    const wrapper = mountPage();
    await flushPromises();
    state(wrapper).selectedFactoryId = 'F006';
    await flushPromises();
    const cost = wrapper.find('[data-testid="section-costStructure"]');
    expect(cost.attributes('data-state')).toBe('value');
    expect(cost.find('[data-testid="cost-total"]').text()).toContain('8,102.1');

    state(wrapper).period = 'year';
    await flushPromises();
    expect(wrapper.find('[data-testid="chart-department_trend"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="section-costStructure"]').exists()).toBe(false);
  });

  it('reads again when the period or the factory changes, and drops the previous factory on failure', async () => {
    const wrapper = mountPage();
    await flushPromises();
    state(wrapper).selectedFactoryId = 'F006';
    await flushPromises();
    state(wrapper).period = 'year';
    await flushPromises();
    expect(api.getCustomerDashboard).toHaveBeenLastCalledWith('F006', 'year');

    api.getCustomerDashboard.mockRejectedValueOnce(new Error('HTTP 403'));
    state(wrapper).selectedFactoryId = 'F007';
    await flushPromises();
    expect(api.getCustomerDashboard).toHaveBeenLastCalledWith('F007', 'year');
    expect(wrapper.find('[data-testid="dashboard-error"]').text()).toContain('HTTP 403');
    expect(wrapper.text()).not.toContain('6,411.01');
    expect(wrapper.find('[data-testid="chart-department_trend"]').exists()).toBe(false);
  });

  it('treats an unsuccessful envelope as a failure instead of an empty dashboard', async () => {
    api.getCustomerDashboard.mockResolvedValue({ success: false, message: '工厂不存在', data: null });
    const wrapper = mountPage();
    await flushPromises();
    state(wrapper).selectedFactoryId = 'F006';
    await flushPromises();
    expect(wrapper.find('[data-testid="dashboard-error"]').text()).toContain('工厂不存在');
    expect(wrapper.find('[data-testid="dashboard-empty"]').exists()).toBe(false);
  });

  it('ignores a late answer for the previously chosen factory', async () => {
    let answerFirst!: (value: unknown) => void;
    api.getCustomerDashboard.mockImplementationOnce(() => new Promise((resolve) => { answerFirst = resolve; }));
    api.getCustomerDashboard.mockResolvedValueOnce({ success: true, data: payload(1200.25) });
    const wrapper = mountPage();
    await flushPromises();
    state(wrapper).selectedFactoryId = 'F006';
    await flushPromises();
    state(wrapper).selectedFactoryId = 'F007';
    await flushPromises();
    answerFirst({ success: true, data: payload(9999.99) });
    await flushPromises();
    expect(wrapper.text()).toContain('1,200.25');
    expect(wrapper.text()).not.toContain('9,999.99');
  });

  it('has one button, and it only reads again', async () => {
    const wrapper = mountPage();
    await flushPromises();
    state(wrapper).selectedFactoryId = 'F006';
    await flushPromises();
    const buttons = wrapper.findAll('button');
    expect(buttons.map((button) => button.attributes('data-testid'))).toEqual(['reload']);
    expect(wrapper.findAll('a, input, textarea, [contenteditable]')).toHaveLength(0);
    await buttons[0].trigger('click');
    await flushPromises();
    expect(api.getCustomerDashboard).toHaveBeenCalledTimes(2);
    expect(api.getCustomerDashboard).toHaveBeenLastCalledWith('F006', 'month');
  });
});

describe('platform customer dashboard is read-only by construction', () => {
  const sources = { page: pageSource, chart: chartSource, api: apiSource };

  it('reaches the server through one GET and nothing that writes', () => {
    expect(apiSource.match(/\badmin(?:Get|Post|Put|Delete)\b|\b(?:get|post|put|del|patch)\(/g)).toEqual(['adminGet', 'adminGet']);
    expect(apiSource).toContain('/smart-bi/dashboard`');
    for (const [name, source] of Object.entries(sources)) {
      expect(source, name).not.toMatch(/adminPost|adminPut|adminDelete|\bpost\(|\bput\(|\bpatch\(|upload|enterFactoryView|smart-bi\/query|router\.push/i);
    }
    // The gate can fire: a write helper in the same text is caught by the same expression.
    expect('adminPost(url)').toMatch(/adminPost|adminPut|adminDelete/);
  });

  it('imports only the factory list and the dashboard read', () => {
    const imports = [...pageSource.matchAll(/from '(@\/api\/[^']+)'/g)].map((match) => match[1]).sort();
    expect(imports).toEqual(['@/api/platformCustomerDashboard', '@/api/platformFactoryMenus']);
    expect(pageSource).not.toMatch(/getFactoryMenuConfig|updateFactoryMenuConfig/);
  });
});

describe('platform customer dashboard wording', () => {
  const used = [...new Set([...pageSource.matchAll(/'(smartbi\.platformDashboard\.[A-Za-z.]+)'/g)].map((match) => match[1]))];
  const dynamic = [
    ...['month', 'quarter', 'year'].map((name) => `smartbi.platformDashboard.period.${name}`),
    ...['sales', 'finance', 'inventory', 'production', 'quality'].map((name) => `smartbi.platformDashboard.section.${name}`),
  ];

  it('finds the keys the page uses', () => {
    expect(used.length).toBeGreaterThan(15);
    expect(used).toContain('smartbi.platformDashboard.title');
  });

  it.each([...used, ...dynamic])('%s exists in Chinese, English and Italian', (key) => {
    const zh = (zhCN as Record<string, string>)[key];
    const en = (enUS as Record<string, string>)[key];
    const it = (itIT as Record<string, string>)[key];
    expect(zh, 'zh-CN').toBeTruthy();
    expect(en, 'en-US').toBeTruthy();
    expect(it, 'it-IT').toBeTruthy();
    expect(en, 'en-US is translated').not.toBe(zh);
    expect(it, 'it-IT is translated').not.toBe(zh);
    expect(/\p{Script=Han}/u.test(en + it), 'no Chinese left in en-US / it-IT').toBe(false);
  });
});

describe('customer dashboard view model', () => {
  it('turns department-keyed rows into one column per department', () => {
    const chart = toChartView('department_trend', payload().sales.charts.department_trend);
    expect(chart?.kind).toBe('line');
    expect(chart?.labels).toEqual(['2026-W49']);
    expect(chart?.series).toEqual([
      { name: '华北部', values: [6411.01] },
      { name: '华南部', values: [3120.5] },
    ]);
  });

  it('keeps a withheld number as null and names a single series after the chart', () => {
    const chart = toChartView('cost', payload().finance.charts.成本结构分析);
    expect(chart?.kind).toBe('pie');
    expect(chart?.series).toEqual([{ name: '成本结构分析', values: [4101.11, null] }]);
  });

  it('renders the three categories on the Java cost pie using its serialized axis fields', () => {
    const chart = toChartView('成本结构分析', {
      chartType: 'PIE',
      title: '成本结构分析',
      xaxisField: 'category',
      yaxisField: 'value',
      data: [
        { category: '原材料', value: 5300.5, percentage: 65.42 },
        { category: '人工', value: 2000.7, percentage: 24.69 },
        { category: '制造费用', value: 800.9, percentage: 9.89 },
      ],
    });
    expect(chart?.kind).toBe('pie');
    expect(chart?.labels).toEqual(['原材料', '人工', '制造费用']);
    expect(chart?.series).toEqual([{ name: '成本结构分析', values: [5300.5, 2000.7, 800.9] }]);
  });

  it('has no procurement section whatever the response carries', () => {
    const view = buildCustomerDashboardView(payload());
    expect(view.sections.map((section) => section.key)).toEqual(['sales', 'finance']);
    expect(JSON.stringify(view)).not.toContain('975311.53');
  });

  it('drops a chart without rows instead of drawing an empty one', () => {
    expect(toChartView('empty', { chartType: 'LINE', data: [] })).toBeNull();
    expect(toChartView('missing', null)).toBeNull();
  });
});
