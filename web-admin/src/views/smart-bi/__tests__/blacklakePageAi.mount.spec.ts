import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { ref, shallowRef } from 'vue';

// B525: 黑湖固定页挂统一「问 AI」按钮 (PageAiChatHost)，点开后走黑湖看板自带的同一个问数抽屉 (FactoryAnalysisChat blacklake)。
const canAskData = ref(true);
vi.mock('echarts-wordcloud', () => ({}));
vi.mock('@/utils/echarts', () => ({}));
vi.mock('vue-echarts', () => ({ default: { name: 'VChart', emits: ['click', 'datazoom'], template: '<div />' } }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({ replace: vi.fn() }) }));
vi.mock('@/composables/useFixedBiSource', () => ({
  explicitNativeBiSource: Symbol('explicitNativeBiSource'),
  useFixedBiSource: () => ({ state: ref('blacklake'), overview: shallowRef(null), period: ref(['2026-11-01', '2026-11-26']), reload: vi.fn() }),
}));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ isFactoryViewReadOnly: false, factoryId: 'LIUSHANMEN', factoryType: 'FOOD', currentRole: 'factory_super_admin', user: { id: 42 } }),
}));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canAccessSmartBI: () => canAskData.value }) }));
vi.mock('../factoryChartExport', () => ({ captureFactoryChartImages: vi.fn(), buildFactoryChartExportPayload: vi.fn(), downloadFactoryChartExport: vi.fn() }));
vi.mock('../components/analysis/AnalysisChatPanel.vue', () => ({ default: { name: 'AnalysisChatPanel', template: '<div class="generic-panel" />' } }));
vi.mock('@/api/smartbi/factory-analysis', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/smartbi/factory-analysis')>(), postFactoryAnalysis: vi.fn(),
}));
vi.mock('../FactoryChartDetails.vue', () => ({ default: { template: '<div />' } }));
vi.mock('../FactoryChartCanvas.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/views/production-analytics/BlacklakeCostAnalysis.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/views/production-analytics/CostLaborReview.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/api/smartbi/factoryGold', () => ({
  getExternalProduction: vi.fn(async () => ({ success: true, data: { rows: [], snapshotCollectedAt: '2026-11-27T00:00:00Z' } })),
  getExternalCost: vi.fn(async () => ({ success: true, data: { permissionMessage: null, summary: { totalCost: 0, issuedMaterialCost: 0, unitCosts: [] }, products: [], daily: [], workOrders: [], materialIssues: [] } })),
  getReportComparison: vi.fn(),
}));
import SourcePage from '../FixedBiSourcePage.vue';
import FactoryAnalysisChat from '../FactoryAnalysisChat.vue';

const stubs = {
  BlacklakeFixedChart: true, RouterLink: { template: '<a><slot /></a>' },
  ElButton: { template: '<button><slot /></button>' },
  ElRadioGroup: { template: '<div><slot /></div>' }, ElRadioButton: { template: '<span><slot /></span>' },
  ElTabs: { template: '<div><slot /></div>' }, ElTabPane: true, ElDatePicker: true, ElEmpty: true, ElAlert: true,
  ElDrawer: { props: ['modelValue'], template: '<div v-if="modelValue"><slot /></div>' },
};
async function show() {
  const w = mount(SourcePage, { props: { page: 'production' }, slots: { default: '<div class="native-page" />' }, global: { stubs } });
  await flushPromises();
  return w;
}

describe('黑湖数据页的统一「问 AI」入口 (B525)', () => {
  beforeEach(() => { canAskData.value = true; });

  it('有数据分析权限时显示入口，点开带当前页面 / 数据源 / 日期筛选，且不自动发送', async () => {
    const w = await show();
    expect(w.find('.native-page').exists()).toBe(false);
    const entry = w.get('[data-testid="page-ai-toggle"]');
    expect(w.findComponent(FactoryAnalysisChat).exists()).toBe(false);
    await entry.trigger('click');
    await flushPromises();
    const chat = w.findComponent(FactoryAnalysisChat);
    expect(chat.exists()).toBe(true);
    const seed = String(chat.props('seedQuestion'));
    expect(seed).toContain('生产');
    expect(seed).toContain('黑湖');
    expect(seed).toContain('2026-11-01');
    expect(seed).toContain('2026-11-26');
    expect(chat.props('blacklake')).toBe(true);
    expect(chat.props('autoSend')).toBe(false);
    // 走黑湖自己的问数抽屉，不是通用面板，也不再多开一个通用抽屉
    expect(w.find('.generic-panel').exists()).toBe(false);
    expect(w.find('[data-testid="page-ai-drawer"]').exists()).toBe(false);
    w.unmount();
  });

  it('阴性：没有数据分析模块权限的账号看不到入口', async () => {
    canAskData.value = false;
    const w = await show();
    expect(w.find('.test-board, .blacklake-board').exists()).toBe(true);
    expect(w.find('[data-testid="page-ai-toggle"]').exists()).toBe(false);
    w.unmount();
  });
});
