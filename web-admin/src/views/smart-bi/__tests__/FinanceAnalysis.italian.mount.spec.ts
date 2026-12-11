/**
 * BI-IT-I18N-R2-1212: 经营分析 → 财务 (FinanceAnalysis) 在 it-IT / en-US 下, 页头、筛选栏、分析类型页签、
 * KPI 标签、图表标题、预警区都不得是写在代码里的中文。
 *
 * 不检查的范围 (来自后端的文字, 见回执): 各 KPI 卡 kpi-sub 里的 description / unavailableReason / 口径说明
 * (ShippedGrossProfit.* 与 metric.description) —— 它们是后端按报告语言生成的响应字段, 这里用 [data-testid]
 * 之外的固定区域取文本, 不把它们算进「界面文字」。
 * 每个用例都配 zh-CN 阳性对照, 同一区域切回中文必须读到中文。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { i18n } from '@/i18n';
import fixture from './fixtures-lsmdemo-finance-profit.json';

const mocks = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('echarts-wordcloud', () => ({}));
vi.mock('@/utils/echarts', () => ({ default: { init: vi.fn(() => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn(), on: vi.fn(), off: vi.fn(), clear: vi.fn() })), getInstanceByDom: vi.fn(), graphic: { LinearGradient: vi.fn() } } }));
vi.mock('@/api/request', () => ({ get: mocks.get, post: vi.fn(), default: { get: vi.fn() } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'LSMDEMO', factoryType: 'FACTORY', user: { id: 1 } }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true, canWrite: () => true, canAccess: () => true }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: { tab: 'profit' }, fullPath: '/x' }), useRouter: () => ({ push: vi.fn(), replace: vi.fn() }) }));
vi.mock('@/api/smartbi', async (orig) => ({
  ...(await orig<typeof import('@/api/smartbi')>()),
  getUploadHistory: vi.fn(async () => ({ success: true, data: [] })),
}));
vi.mock('@/api/smartbi/dataRange', () => ({ getGoldDataRange: vi.fn(async () => { throw new Error('no gold'); }) }));
vi.mock('@/api/smartbi/gold', () => ({ getFinanceSummary: vi.fn() }));
vi.mock('@/composables/useCapability', async () => {
  const { ref } = await import('vue');
  return { useCapability: () => ({ fetchCapability: vi.fn(), hasAll: () => true, missingOf: () => [], available: ref(true), loading: ref(false), suggestions: ref([]) }) };
});

import FinanceAnalysis from '../FinanceAnalysis.vue';

const HAN = /\p{Script=Han}/u;
const stubs = { teleport: true, TemplateGrid: true, UnlockMoreCTA: true, DynamicChartRenderer: true, ChartInsightProvider: true, ChartTypeSelector: true, ShippedGrossProfitCard: true, CapabilityGate: { template: '<div><slot /></div>' } };

async function mountPage() {
  mocks.get.mockImplementation(async (url: string) => {
    if (url.includes('/smart-bi/analysis/finance')) return fixture;
    return { success: true, data: [] };
  });
  vi.spyOn(console, 'warn').mockImplementation(() => {});
  const w = mount(FinanceAnalysis, { global: { plugins: [ElementPlus], stubs } });
  await flushPromises();
  await flushPromises();
  return w;
}

/** 界面文字区域: 页头 / 筛选栏 / 分析类型页签 / KPI 标签 / 图表标题 / 预警区。不含后端给的 description。 */
function uiText(w: Awaited<ReturnType<typeof mountPage>>) {
  const pick = (selector: string) => w.findAll(selector).map(el => el.text());
  return [
    ...pick('.page-header'), ...pick('.filter-card'), ...pick('.kpi-label'),
    ...pick('.chart-card .card-header'), ...pick('.content-section .card-header'), ...pick('.type-switch-card'), ...pick('.warning-list'),
  ].join('\n');
}

beforeEach(() => { mocks.get.mockReset(); });
afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

describe('FinanceAnalysis 界面文字跟随语言', () => {
  it('it-IT: 页头/筛选/KPI 标签/图表标题/预警区没有汉字, 且读得到意大利语', async () => {
    i18n.global.locale.value = 'it-IT';
    const text = uiText(await mountPage());
    for (const word of ['Analisi finanziaria', 'Aggiorna', 'Intervallo di date', 'Utile lordo', 'Utile netto', 'Avvisi di rischio']) {
      expect(text).toContain(word);
    }
    expect(text.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
  });

  it('en-US: 同一区域没有汉字', async () => {
    i18n.global.locale.value = 'en-US';
    const text = uiText(await mountPage());
    expect(text).toContain('Financial analysis');
    expect(text).toContain('Gross profit');
    expect(text.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
  });

  it('zh-CN 阳性对照: 同一区域仍是中文', async () => {
    i18n.global.locale.value = 'zh-CN';
    const text = uiText(await mountPage());
    for (const word of ['财务分析', '刷新', '日期范围', '毛利润', '净利润', '预警提醒']) expect(text).toContain(word);
  });

  it('it-IT: 分析类型页签标签是意大利语 (getter 跟随当前语言)', async () => {
    i18n.global.locale.value = 'it-IT';
    const w = await mountPage();
    const tabs = w.findAll('.type-switch-card').map(el => el.text()).join('\n');
    expect(tabs).toContain('Analisi degli utili');
    expect(tabs.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
  });
});
