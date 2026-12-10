import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { ElButton } from 'element-plus';
import type { Component } from 'vue';
import type { CapabilityResponse } from '@/composables/useCapability';

const getGoldDataRangeMock = vi.fn(async () => ({ factoryId: 'F006', minDate: '2026-11-01', maxDate: '2026-11-30', dayCount: 30 }));
vi.mock('@/api/smartbi/dataRange', () => ({
  getGoldDataRange: () => getGoldDataRangeMock(),
}));
vi.mock('@/api/smartbi/gold', () => ({ getKpiSummary: vi.fn(), getTrendBundle: vi.fn() }));

// executive 路径: 有一张 KPI 卡 (非空状态, 洞察区才渲染); 自定义洞察接口由用例控制
const customInsightMock = vi.fn();
const getMock = vi.fn(async (url: string) => {
  if (url.includes('/insights/custom')) return customInsightMock(url);
  return {
    success: true,
    data: { code: 200, data: { kpiCards: [{ title: '订单金额', value: '1.0万', rawValue: 10000 }], charts: {}, rankings: {}, aiInsights: [], alerts: [] } },
  };
});
vi.mock('@/api/request', () => ({ get: (...a: unknown[]) => getMock(...(a as [string])) }));

const salesSummaryMock = vi.fn();
const uploadHistoryMock = vi.fn();
vi.mock('@/api/smartbi/upload', () => ({ getUploadHistory: (...args: unknown[]) => uploadHistoryMock(...args) }));
const { auth, overviewMock, externalCostMock, authorizationsMock } = vi.hoisted(() => ({
  auth: { factoryId: 'F006', factoryType: 'FACTORY', currentRole: 'factory_super_admin' },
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

// SSE 流式入口失败(503) → 走 JSON 备份路径
vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 503 })));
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
    suggestions: { value: [] as CapabilityResponse['unlock_suggestions'] },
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
import { i18n } from '@/i18n';
import { ApiError } from '@/types/api';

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

async function mountDashboard(stubs: Record<string, Component> = {}) {
  const wrapper = mount(Dashboard, {
    global: {
      stubs: { ...globalStubs, ...stubs },
      directives: { loading: () => undefined },
    },
  });
  await flushPromises();
  await flushPromises();
  return wrapper;
}



const ERR_ZH = '自定义区间的 AI 洞察暂不可用（服务未开启或出错），请稍后重试';

describe('B589 驾驶舱自定义区间 AI 洞察: 失败要如实显示, 不能吞掉', () => {
  beforeEach(() => {
    i18n.global.locale.value = 'zh-CN';
    auth.factoryId = 'F006';
    getMock.mockClear();
    customInsightMock.mockReset();
    salesSummaryMock.mockReset().mockResolvedValue(null);
    uploadHistoryMock.mockReset().mockResolvedValue({ success: true, data: [] });
    overviewMock.mockReset().mockResolvedValue({ success: true, data: null });
    vi.spyOn(console, 'warn').mockImplementation(() => {});
  });
  afterEach(() => vi.restoreAllMocks());

  it('/insights/custom 返回 503 → 洞察区显示明确错误文案和状态码, 且不是「暂无分析」', async () => {
    customInsightMock.mockRejectedValue(new ApiError('Dashboard insights are disabled', undefined, 503));
    const wrapper = await mountDashboard();
    expect(customInsightMock).toHaveBeenCalledOnce();
    const err = wrapper.get('[data-testid="insight-error"]');
    expect(err.text()).toContain(ERR_ZH);
    expect(err.text()).toContain('503');
    expect(wrapper.find('.insight-section .empty-state-stub').exists()).toBe(false);
    wrapper.unmount();
  });

  it('阳性对照: 调用成功 → 渲染洞察内容, 没有错误提示', async () => {
    customInsightMock.mockResolvedValue({
      success: true,
      data: { data: [{ level: 'normal', category: '销售', message: '本区间销量稳定', actionSuggestion: null }] },
    });
    const wrapper = await mountDashboard();
    expect(wrapper.get('.insight-section').text()).toContain('本区间销量稳定');
    expect(wrapper.find('[data-testid="insight-error"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it('shows a primary-colored tour action that expands the hidden insights', async () => {
    customInsightMock.mockResolvedValue({
      success: true,
      data: { data: Array.from({ length: 5 }, (_, i) => ({
        level: 'normal', category: '销售', message: `销售洞察 ${i + 1}`,
      })) },
    });
    const wrapper = await mountDashboard({ 'el-button': ElButton });
    try {
      const section = wrapper.get('[data-tour="dashboard.insight"]');
      const toggle = section.get('button[data-tour="dashboard.analysis"]');
      expect(section.attributes('data-tour-data')).toBe('ready');
      expect(toggle.attributes('data-tour-action')).toBe('click');
      // The theme gives link buttons primary text and solid-primary buttons white text.
      expect(toggle.classes()).toContain('is-link');
      expect(toggle.classes()).toContain('el-button--primary');
      expect(toggle.text()).toBe('展开更多 (2 条)');
      expect(section.findAll('.insight-item')).toHaveLength(3);

      await toggle.trigger('click');
      expect(toggle.text()).toBe('收起');
      expect(section.findAll('.insight-item')).toHaveLength(5);
      expect(section.attributes('data-tour-data')).toBe('ready');
    } finally {
      wrapper.unmount();
    }
  });

  it('阴性对照: 成功但没有洞察 (无数据) → 显示「暂无分析」空状态, 与错误区分', async () => {
    customInsightMock.mockResolvedValue({ success: true, data: { data: [] } });
    const wrapper = await mountDashboard();
    expect(wrapper.find('[data-testid="insight-error"]').exists()).toBe(false);
    expect(wrapper.find('.insight-section .empty-state-stub[data-type="no-analysis"]').exists()).toBe(true);
    expect(wrapper.get('.insight-section').text()).not.toContain(ERR_ZH);
    wrapper.unmount();
  });

  it('en-US / it-IT 文案存在 (非 key 原样回显)', async () => {
    for (const loc of ['en-US', 'it-IT'] as const) {
      i18n.global.locale.value = loc;
      customInsightMock.mockReset().mockRejectedValue(new ApiError('x', undefined, 503));
      const wrapper = await mountDashboard();
      const text = wrapper.get('[data-testid="insight-error"]').text();
      expect(text).not.toContain('common.dashboard.customInsight');
      expect(text).toContain('503');
      wrapper.unmount();
    }
  });
});
