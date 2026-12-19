/**
 * LSM-COSTBI-DASH-KPI: 驾驶舱在无上传数据、业务库有销售订单时, KPI 直接显示系统数据
 * (与经营分析页「销售订单」同一接口 getFactorySalesSummary); 两者都没有 → 如实空状态。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';

const getGoldDataRangeMock = vi.fn(async () => ({ factoryId: 'LSMDEMO', minDate: null, maxDate: null, dayCount: 0 }));
vi.mock('@/api/smartbi/dataRange', () => ({
  getGoldDataRange: (...a: unknown[]) => getGoldDataRangeMock(...a),
}));
vi.mock('@/api/smartbi/gold', () => ({ getKpiSummary: vi.fn(), getTrendBundle: vi.fn() }));

// executive 路径: 无上传数据 → 空 kpiCards
const getMock = vi.fn(async (_url: string) => ({
  success: true,
  data: { code: 200, data: { kpiCards: [], charts: {}, rankings: {}, aiInsights: [], alerts: [] } },
}));
vi.mock('@/api/request', () => ({ get: (...a: unknown[]) => getMock(...(a as [string])) }));

const salesSummaryMock = vi.fn();
const uploadHistoryMock = vi.fn();
vi.mock('@/api/smartbi/upload', () => ({ getUploadHistory: (...args: unknown[]) => uploadHistoryMock(...args) }));
const { auth, overviewMock, externalCostMock, authorizationsMock } = vi.hoisted(() => ({
  auth: { user: { id: 1 }, factoryId: 'F006', factoryType: 'FACTORY', currentRole: 'factory_super_admin' },
  overviewMock: vi.fn(),
  externalCostMock: vi.fn(),
  authorizationsMock: vi.fn(),
}));
vi.mock('@/api/smartbi/factoryGold', () => ({
  getExternalProductionOverview: overviewMock,
  getExternalCost: externalCostMock,
}));
vi.mock('@/api/externalIntegrations', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/api/externalIntegrations')>(),
  getFactoryExternalAuthorizations: authorizationsMock,
}));
vi.mock('@/api/smartbi/factoryOverview', () => ({
  getFactorySalesSummary: (...a: unknown[]) => salesSummaryMock(...a),
}));

vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 200 })));
vi.mock('@/api/smartbi', () => ({
  getUploadHistory: vi.fn(async () => ({ success: true, data: [] })),
  getDynamicAnalysis: vi.fn(async () => ({ success: true, data: { kpiCards: [], charts: [] } })),
}));

// ── auth store: RESTAURANT tenant (gold default path) ────────
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => auth,
}));
// ── permission store: can view price + can upload ────────────
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({
    currentUserId: '1',
    currentFactoryId: auth.factoryId,
    currentRole: auth.currentRole,
    isDbLoaded: true,
    isUserModuleAccessLoaded: true,
    canRead: () => true,
    canWrite: () => true,
    canViewPrice: true,
  }),
}));
vi.mock('vue-router', () => ({
  useRouter: () => ({ push: vi.fn() }),
}));

// ── capability composable: report MISSING fields so that, if any KPI card were
//    still wrapped in <CapabilityGate>, it WOULD show the "需上传" placeholder.
//    This is what Task 2 must bypass for gold cards. ──────────
vi.mock('@/composables/useCapability', () => ({
  useCapability: () => ({
    fetchCapability: vi.fn(async () => null),
    hasAll: () => false, // nothing satisfied → placeholder path if gated
    missingOf: (reqs: string[]) => reqs,
    available: { value: new Set<string>() },
    loading: { value: false },
    suggestions: { value: [] },
  }),
}));

// ── echarts + chart composables (no real charts in jsdom) ────
vi.mock('@/utils/echarts', () => ({
  default: {
    init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }),
    connect: vi.fn(),
    graphic: { LinearGradient: class { constructor() {} } },
  },
}));
vi.mock('@/composables/useChartResize', () => ({
  useChartResize: () => ({ observe: vi.fn(), disconnect: vi.fn() }),
}));
vi.mock('@/composables/useChartEnhancer', () => ({
  enhanceChartDefaults: (o: unknown) => o,
}));

// ── child components → trivial stubs ─────────────────────────
vi.mock('@/components/smartbi/SmartBIEmptyState.vue', () => ({
  default: { props: ['type'], template: '<div class="empty-state-stub" :data-type="type" />' },
}));
vi.mock('@/components/smartbi/ChartSkeleton.vue', () => ({
  default: { template: '<div class="skeleton-stub" />' },
}));
vi.mock('./components/TemplateGrid.vue', () => ({
  default: { template: '<div class="template-grid-stub" />' },
}));
vi.mock('./components/RestaurantGoldGrid.vue', () => ({
  default: { template: '<div class="restaurant-gold-grid-stub" />' },
}));
vi.mock('@/components/UnlockMoreCTA.vue', () => ({
  default: { template: '<div class="unlock-cta-stub" />' },
}));
// CapabilityGate stub mirroring the real component's gold-mode bypass:
//  - `force` (gold mode) → render the default slot only, NO placeholder.
//  - otherwise (capability unsatisfied, see useCapability mock) → render the
//    real "此分析需上传含..." placeholder text so the test can detect a gold
//    card that is (wrongly) still gated.
vi.mock('@/components/CapabilityGate.vue', () => ({
  default: {
    props: ['requires', 'cardId', 'fallback', 'force'],
    template:
      '<div class="capability-gate-stub">' +
      '<template v-if="force"><slot /></template>' +
      '<template v-else>' +
      '<div class="cap-placeholder">此分析需上传含 {{ (requires || []).join(" / ") }} 的数据</div>' +
      '<slot />' +
      '</template>' +
      '</div>',
  },
}));

import Dashboard from '../Dashboard.vue';
import { factorySalesOverview } from '../components/analysis/factoryOverviewBullets';
import { i18n, whenLocaleReady } from '@/i18n';
import { explicitLocale, setExplicitLocale } from '@/i18n/preferences';
import Home from '@/views/dashboard/index.vue';

// Element Plus stubs — keep slots rendering, expose v-model where it matters.
const globalStubs = {
  TemplateGrid: { template: '<div class="template-grid-stub" />' },
  UCard: { template: '<section><slot name="header" /><slot /></section>' },
  UButton: { props: ['to'], template: '<a :href="to"><slot /></a>' },
  PendingApprovalsWidget: true,
  PendingTransferConfirmWidget: true,
  'el-card': { template: '<div class="el-card"><slot name="header" /><slot /></div>' },
  'el-row': { template: '<div class="el-row"><slot /></div>' },
  'el-col': { template: '<div class="el-col"><slot /></div>' },
  'el-button': { emits: ['click'], template: '<button @click="$emit(\'click\')"><slot /></button>' },
  'el-icon': { template: '<i><slot /></i>' },
  'el-link': { template: '<a><slot /></a>' },
  'el-tag': { template: '<span class="el-tag"><slot /></span>' },
  'el-tooltip': { template: '<div><slot /></div>' },
  'el-alert': { props: ['title'], template: '<div class="el-alert"><slot name="title">{{ title }}</slot><slot /></div>' },
  'el-empty': { props: ['description'], template: '<div class="el-empty">{{ description }}<slot /></div>' },
  'el-skeleton': { template: '<div class="el-skeleton" />' },
  'el-radio-group': { template: '<div class="el-radio-group"><slot /></div>' },
  'el-radio-button': { template: '<button class="el-radio-button"><slot /></button>' },
  // these two are the data-source picker controls; render so text would surface IF present
  'el-select': {
    props: ['modelValue', 'placeholder'],
    template: '<select class="el-select" :data-placeholder="placeholder"><slot /></select>',
  },
  'el-option': { props: ['label', 'value'], template: '<option :value="value">{{ label }}<slot /></option>' },
  'el-date-picker': {
    props: ['modelValue'],
    template: '<div class="el-date-picker" />',
  },
};

async function mountDashboard() {
  const wrapper = mount(Dashboard, {
    global: {
      stubs: globalStubs,
      directives: { loading: () => undefined },
    },
  });
  await flushPromises();
  await flushPromises();
  return wrapper;
}


const summary = {
  orderCount: 40, effectiveOrderCount: 36, cancelledCount: 2, draftCount: 1, rejectedCount: 1,
  inFlightCount: 5, orderAmount: 366100, ordersWithoutAmount: 0,
  firstOrderDate: '2026-01-01', lastOrderDate: '2026-11-17', topCustomers: [], topProducts: [],
};

describe('Dashboard KPI — 无上传数据时回退系统销售订单', () => {
  beforeEach(() => {
    i18n.global.locale.value = 'zh-CN';
    auth.factoryId = 'LSMDEMO';
    salesSummaryMock.mockReset();
    getMock.mockClear();
    uploadHistoryMock.mockReset().mockResolvedValue({ success: true, data: [] });
    overviewMock.mockReset().mockResolvedValue({ success: true, data: null });
  });

  it('系统有订单: KPI 显示系统数据且带来源说明', async () => {
    salesSummaryMock.mockResolvedValue(summary);
    const wrapper = await mountDashboard();
    expect(salesSummaryMock).toHaveBeenCalledOnce();
    const kpi = wrapper.find('.kpi-section').text();
    expect(kpi).toContain('订单金额');
    expect(kpi).toContain('36');          // 有效订单数, 与分析页同口径
    expect(kpi).toContain('订单金额36.6万');  // 与分析页 fmtWan 同口径
    expect(kpi).toContain('有效订单数36');
    expect(kpi).toContain('在途订单5');
    expect(kpi).toContain('在途订单');
    const sourceNote = wrapper.get('[data-testid="system-sales-source-note"]');
    expect(sourceNote.text()).toBe('以下 KPI 来自业务系统销售订单（全部历史，不含已取消、草稿、财务驳回）。销售图表与排行需要相应的销售报表，更多见 经营分析。');
    expect(sourceNote.get('a').text()).toBe('经营分析');
    expect(wrapper.find('.empty-state-stub[data-type="no-data"]').exists()).toBe(false);
  });

  it('阴性对照: 上传与系统都没有 → 空状态, 不出现 KPI 数值和来源说明', async () => {
    salesSummaryMock.mockResolvedValue({ ...summary, orderCount: 0, effectiveOrderCount: 0, inFlightCount: 0, orderAmount: null });
    const wrapper = await mountDashboard();
    expect(wrapper.find('.empty-state-stub[data-type="no-data"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="system-sales-source-note"]').exists()).toBe(false);
    expect(wrapper.find('.kpi-section').text()).not.toContain('36');
  });

  it('阴性对照: 系统接口失败 → 保持空状态, 不造数', async () => {
    salesSummaryMock.mockRejectedValue(new Error('boom'));
    const wrapper = await mountDashboard();
    expect(wrapper.find('.empty-state-stub[data-type="no-data"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="system-sales-source-note"]').exists()).toBe(false);
  });

  it('recognizes a usable production upload on a later page without hiding template analysis', async () => {
    salesSummaryMock.mockResolvedValue(null);
    uploadHistoryMock.mockResolvedValueOnce({
      success: true, data: Array.from({ length: 200 }, () => ({ status: 'FAILED', rowCount: 7 })),
    }).mockResolvedValueOnce({
      success: true, data: [{ status: 'COMPLETED', rowCount: 0 }, { status: 'COMPLETED', rowCount: 9, tableType: 'PRODUCTION' }],
    });
    const wrapper = await mountDashboard();
    expect(uploadHistoryMock).toHaveBeenLastCalledWith({ page: 1, size: 200 });
    expect(wrapper.get('[data-testid="dashboard-sales-empty"]').text()).toBe('所选期间没有销售类数据');
    expect(wrapper.find('.empty-state-stub[data-type="no-data"]').exists()).toBe(false);
    expect(wrapper.find('.ranking-section').exists()).toBe(false);
    expect(wrapper.find('.insight-section').exists()).toBe(false);
    expect(wrapper.find('.template-grid-stub').exists()).toBe(true);
    wrapper.unmount();
  });

  it('does not ask for uploads when upload history is unreadable', async () => {
    salesSummaryMock.mockResolvedValue(null);
    uploadHistoryMock.mockResolvedValue({ success: false, data: [] });
    const wrapper = await mountDashboard();
    expect(wrapper.find('[data-testid="dashboard-sales-empty"]').exists()).toBe(true);
    expect(wrapper.find('.empty-state-stub[data-type="no-data"]').exists()).toBe(false);
    wrapper.unmount();
  });
});

describe('首页与驾驶舱的黑湖生产来源', () => {
  const emptySales = { ...summary, orderCount: 0, effectiveOrderCount: 0, inFlightCount: 0, orderAmount: null };
  const overview = {
    sourceSystem: 'blacklake', sourceLabel: '黑湖', stale: true,
    snapshotCollectedAt: '2026-11-22T00:01:00Z',
    latestReportDate: '2026-11-22', latestOutput: [{ unit: 'KG', quantity: 120.5 }, { unit: '盒', quantity: 10 }],
    weekOutput: [{ unit: 'KG', quantity: 260 }],
    weekStart: '2026-11-16', weekEnd: '2026-11-22',
  };

  beforeEach(() => {
    salesSummaryMock.mockResolvedValue(emptySales);
    uploadHistoryMock.mockReset().mockResolvedValue({ success: true, data: [] });
    overviewMock.mockReset();
    externalCostMock.mockReset();
    authorizationsMock.mockReset();
    getMock.mockImplementation(async (url) => ({
      success: true,
      data: {
        code: 200, data: { kpiCards: [], charts: {}, rankings: {}, aiInsights: [], alerts: [] },
        ...(url.includes('/reports/dashboard/overview') && { todayOutput: 0, completedBatches: 0 }),
      },
    }));
  });

  it('两处入口展示同一快照和工单数，首页收起原生卡，驾驶舱收起报表空态', async () => {
    auth.factoryId = 'FACTORY-EXTERNAL-FIXTURE';
    overviewMock.mockResolvedValue({ success: true, data: overview });
    externalCostMock.mockResolvedValue({ success: true, data: { summary: { workOrderCount: 7 }, stale: false } });
    const home = mount(Home, { global: { stubs: globalStubs, directives: { loading: () => undefined } } });
    const cockpit = await mountDashboard();
    await vi.waitFor(() => expect(home.find('[data-stat="设备告警"]').exists()).toBe(true));
    for (const view of [home, cockpit]) {
      const card = view.get('[data-testid="blacklake-production-overview"]');
      expect(card.text()).toContain('本厂生产数据来自黑湖');
      expect(card.text()).toContain('120.5 KG、10 盒');
      expect(card.text()).toContain('260 KG');
      expect(card.text()).toContain('7 单');
      expect(card.text()).toContain('数据未更新 · 采集于');
      expect(card.get('time').attributes('datetime')).toBe(overview.snapshotCollectedAt);
      expect(card.get('a[href="/production/analysis-query?tab=data-analysis"]').text()).toBe('生产数据分析');
      expect(card.get('a[href="/production-analytics/cost"]').text()).toBe('成本分析');
    }
    expect(home.find('[data-stat="今日产量"]').exists()).toBe(false);
    expect(cockpit.find('.empty-state-stub[data-type="no-data"]').exists()).toBe(false);
    expect(externalCostMock).toHaveBeenCalledTimes(2);
    expect(externalCostMock).toHaveBeenCalledWith({
      factoryId: auth.factoryId, startDate: '2026-11-16', endDate: '2026-11-22',
    }, true);
    home.unmount();
    cockpit.unmount();
  });

  it.each(['F006', 'WEIMEI-FIXTURE'])('未配置黑湖的 %s 保持原生数据', async (factoryId) => {
    auth.factoryId = factoryId;
    overviewMock.mockResolvedValue({ success: true, data: null });
    const home = mount(Home, { global: { stubs: globalStubs, directives: { loading: () => undefined } } });
    const cockpit = await mountDashboard();
    await vi.waitFor(() => expect(home.get('[data-stat="今日产量"]').text()).toContain('0 kg'));
    expect(home.get('[data-stat="完成批次"]').text()).toContain('0 个');
    expect(cockpit.find('.empty-state-stub[data-type="no-data"]').exists()).toBe(true);
    expect(home.find('[data-testid="blacklake-production-overview"]').exists()).toBe(false);
    expect(cockpit.find('[data-testid="blacklake-production-overview"]').exists()).toBe(false);
    expect(externalCostMock).not.toHaveBeenCalled();
    home.unmount();
    cockpit.unmount();
  });

  it('黑湖工厂缺经营分析权限时提示来源，不显示数量或原生零值', async () => {
    auth.factoryId = 'FACTORY-EXTERNAL-FIXTURE';
    overviewMock.mockRejectedValue(Object.assign(new Error('403'), { status: 403 }));
    authorizationsMock.mockResolvedValue({ blacklake: { authorized: true } });
    const home = mount(Home, { global: { stubs: globalStubs, directives: { loading: () => undefined } } });
    await vi.waitFor(() => expect(home.get('[data-testid="blacklake-production-overview"]').text())
      .toContain('本厂生产数据来自黑湖。当前身份没有经营分析查看权限。'));
    expect(home.find('[data-stat="今日产量"]').exists()).toBe(false);
    expect(authorizationsMock).toHaveBeenCalledWith(auth.factoryId, true);
    expect(externalCostMock).not.toHaveBeenCalled();
    home.unmount();
  });

  it('权限回读失败时不把原生零值当成确定的产量', async () => {
    auth.factoryId = 'FACTORY-EXTERNAL-FIXTURE';
    overviewMock.mockRejectedValue(Object.assign(new Error('403'), { status: 403 }));
    authorizationsMock.mockRejectedValue(new Error('数据源读取失败'));
    const home = mount(Home, { global: { stubs: globalStubs, directives: { loading: () => undefined } } });
    await vi.waitFor(() => expect(home.get('[role="alert"]').text()).toContain('暂时无法核实本厂生产数据来源'));
    expect(home.find('[data-stat="今日产量"]').exists()).toBe(false);
    expect(externalCostMock).not.toHaveBeenCalled();
    home.unmount();
  });
});

describe('后端按价格权限去掉金额 (amountsHidden)', () => {
  const card = (key: string, title: string, rawValue: number) => ({ key, title, value: String(rawValue), rawValue });
  const counts = [card('bill_count', '账单数', 45), card('store_count', '门店数', 3)];
  const respond = (data: Record<string, unknown>) => getMock.mockImplementation(async () => ({
    success: true,
    data: { code: 200, data: { kpiCards: [], charts: {}, rankings: {}, aiInsights: [], alerts: [], ...data } },
  }));

  beforeEach(() => {
    auth.factoryId = 'F006';
    overviewMock.mockReset().mockResolvedValue({ success: true, data: null });
    salesSummaryMock.mockReset().mockResolvedValue(summary);
    getMock.mockClear();
    i18n.global.locale.value = 'zh-CN';
  });
  afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

  it.each([
    ['zh-CN', '当前权限下不显示金额'],
    ['en-US', 'Amounts are not shown with your current permissions'],
    ['it-IT', 'Gli importi non sono visibili con le autorizzazioni attuali'],
  ] as const)('%s: 只留计数和一句说明, 不写 0、不写暂无数据或请上传', async (locale, text) => {
    i18n.global.locale.value = locale;
    respond({ amountsHidden: true, kpiCards: counts });
    const wrapper = await mountDashboard();
    expect(wrapper.get('[data-testid="amounts-hidden-note"]').text()).toContain(text);
    const kpi = wrapper.get('.kpi-section').text();
    expect(kpi).toContain('45');
    expect(kpi).toContain('3');
    for (const word of ['营收', '销售额', '笔均金额', '暂无', '上传', '--']) expect(kpi).not.toContain(word);
    expect(wrapper.text()).not.toContain('区域销售分布');
    expect(wrapper.find('.empty-state-stub[data-type="no-data"]').exists()).toBe(false);
    expect(wrapper.find('.unlock-cta-stub').exists()).toBe(false);
    // 金额图是按权限去掉的, 不是没有数据: 不再去找别的区间
    expect(getMock.mock.calls.filter(([url]) => url.includes('/dashboard/executive/custom'))).toHaveLength(0);
    wrapper.unmount();
  });

  it('updates the mounted dashboard and stable KPI titles when switching to English and Italian', async () => {
    uploadHistoryMock.mockResolvedValue({ success: true, data: [] });
    respond({ amountsHidden: true, kpiCards: counts });
    const initialLocale = explicitLocale.value;
    const wrapper = await mountDashboard();
    try {
      expect(wrapper.get('h1').text()).toBe('经营驾驶舱');
      for (const [locale, expected] of [
        ['en-US', ['Business dashboard', 'Refresh data', 'Order count', 'Sales outlets']],
        ['it-IT', ['Cruscotto aziendale', 'Aggiorna dati', 'Numero di ordini', 'Punti vendita']],
      ] as const) {
        setExplicitLocale(locale);
        await whenLocaleReady();
        await flushPromises();
        expect(i18n.global.locale.value).toBe(locale);
        const values = [
          wrapper.get('h1').text(),
          wrapper.findAll('.header-right button')[1].text(),
          wrapper.get('.kpi-card.orders .kpi-label').text(),
          wrapper.get('.kpi-card.customers .kpi-label').text(),
        ];
        expect.soft(values, locale).toEqual(expected);
        for (const text of values) expect.soft(text, locale).not.toMatch(/[\u4e00-\u9fff]/);
      }
    } finally {
      wrapper.unmount();
      setExplicitLocale(initialLocale);
      await whenLocaleReady();
    }
  });

  it('formats the same revenue KPI across the three dashboard languages', async () => {
    respond({ kpiCards: [card('total_revenue', '总营收', 141000), ...counts] });
    const wrapper = await mountDashboard();
    try {
      const value = () => wrapper.get('.kpi-card.revenue .kpi-value').text();
      expect(value()).toBe('14.1万');
      i18n.global.locale.value = 'en-US';
      await flushPromises();
      expect(value()).toBe('141K');
      i18n.global.locale.value = 'it-IT';
      await flushPromises();
      expect(value()).toBe('141 mila');
    } finally {
      wrapper.unmount();
    }
  });

  it('认不出的计数卡不会被当成销售额', async () => {
    respond({ amountsHidden: true, kpiCards: [card('batches', '批数', 12)] });
    const wrapper = await mountDashboard();
    const kpi = wrapper.get('.kpi-section').text();
    expect(kpi).toContain('批数12');
    expect(kpi).not.toContain('指标');
    expect(wrapper.find('[data-testid="amounts-hidden-note"]').exists()).toBe(true);
    wrapper.unmount();
  });

  it('系统销售订单回退也只显示单数', async () => {
    respond({ amountsHidden: true });
    salesSummaryMock.mockResolvedValue({ ...summary, orderAmount: null, amountsHidden: true });
    const wrapper = await mountDashboard();
    const kpi = wrapper.get('.kpi-section').text();
    expect(kpi).toContain('有效订单数36');
    expect(kpi).not.toContain('金额');
    expect(wrapper.find('[data-testid="system-sales-source-note"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it('阴性对照: 看得到金额的账号照常显示, 没有说明', async () => {
    respond({ kpiCards: [card('total_revenue', '总营收', 7833.47), ...counts, card('avg_bill_value', '客单价', 174.08)],
      rankings: { region: [{ rank: 1, name: '华北', value: 2727.45, target: 0, completionRate: 0, alertLevel: 'RED' }] } });
    const wrapper = await mountDashboard();
    expect(wrapper.get('.kpi-section').text()).toContain('总营收');
    expect(wrapper.text()).toContain('区域销售分布');
    expect(wrapper.find('[data-testid="amounts-hidden-note"]').exists()).toBe(false);
    wrapper.unmount();
  });
});

describe('经营分析「销售订单」卡', () => {
  it('金额按权限去掉时写单数和说明, 不说「没有填金额」', () => {
    const hidden = factorySalesOverview({ ...summary, orderAmount: null, amountsHidden: true });
    expect(hidden.bullets[0]).toContain('有效订单 36 张');
    expect(hidden.bullets).toContain('当前权限下不显示金额');
    expect(hidden.summary).not.toContain('填金额');
    expect(hidden.summary).not.toContain('万元');
    expect(factorySalesOverview(summary).summary).toContain('36.61万元');
  });
});

// LSM-KPI-RANGE-1203: 系统销售订单接口只有「全部历史」口径。用户收窄到自定义区间且该区间
// 没有上传数据时, KPI 不能拿全部历史的数冒充该区间 (prod 12-01..12-03 曾显示 239.7万/711 单)。
describe('Dashboard KPI — 自定义区间不套用全部历史的系统销售订单', () => {
  const allTime = {
    orderCount: 720, effectiveOrderCount: 711, cancelledCount: 5, draftCount: 2, rejectedCount: 2,
    inFlightCount: 2, orderAmount: 2396700, ordersWithoutAmount: 0,
    firstOrderDate: '2026-01-02', lastOrderDate: '2026-11-29', topCustomers: [], topProducts: [],
  };
  const rangeKey = (id: string) => `smartbi-dashboard-range:${id}`;

  beforeEach(() => {
    i18n.global.locale.value = 'zh-CN';
    auth.factoryId = 'LSMDEMO';
    localStorage.clear();
    salesSummaryMock.mockReset().mockResolvedValue(allTime);
    uploadHistoryMock.mockReset().mockResolvedValue({ success: true, data: [] });
    overviewMock.mockReset().mockResolvedValue({ success: true, data: null });
    getGoldDataRangeMock.mockReset().mockResolvedValue({
      factoryId: 'LSMDEMO', minDate: '2026-01-01', maxDate: '2026-11-29', dayCount: 300,
    });
    getMock.mockReset().mockImplementation(async () => ({
      success: true,
      data: { code: 200, data: { kpiCards: [], metricCards: [], charts: {}, rankings: {}, aiInsights: [], alerts: [] } },
    }));
  });
  afterEach(() => {
    localStorage.clear();
    getGoldDataRangeMock.mockReset().mockResolvedValue({ factoryId: 'LSMDEMO', minDate: null, maxDate: null, dayCount: 0 });
  });

  it('收窄区间无数据: 不显示全部历史的订单金额/单数, 不出系统来源说明', async () => {
    localStorage.setItem(rangeKey('LSMDEMO'), JSON.stringify(['2026-12-01', '2026-12-03']));
    const wrapper = await mountDashboard();
    // 请求确实带着用户选的区间
    expect(getMock.mock.calls.map(([u]) => u)).toContain(
      '/LSMDEMO/smart-bi/dashboard/executive/custom?startDate=2026-12-01&endDate=2026-12-03');
    expect(salesSummaryMock).not.toHaveBeenCalled();
    const text = wrapper.text();
    for (const leaked of ['239.7万', '3,370.9', '711', '在途订单', '有效订单数']) expect(text).not.toContain(leaked);
    expect(wrapper.find('[data-testid="system-sales-source-note"]').exists()).toBe(false);
    expect(text).toContain('自定义区间 · 2026-12-01 至 2026-12-03');
    wrapper.unmount();
  });

  it('阳性对照: 全部历史 (默认区间) 仍回退系统销售订单并标明全部历史', async () => {
    const wrapper = await mountDashboard();
    expect(getMock.mock.calls.map(([u]) => u)).toContain(
      '/LSMDEMO/smart-bi/dashboard/executive/custom?startDate=2026-01-01&endDate=2026-11-29');
    expect(salesSummaryMock).toHaveBeenCalledOnce();
    const kpi = wrapper.get('.kpi-section').text();
    expect(kpi).toContain('订单金额239.7万');
    expect(kpi).toContain('有效订单数711');
    expect(kpi).toContain('在途订单2');
    expect(wrapper.get('[data-testid="system-sales-source-note"]').text()).toContain('全部历史');
    wrapper.unmount();
  });
});
