/**
 * BI-IT-I18N-1211: 意大利语(it-IT)登录后, 首页正文和 SmartBI「模板分析」区块不得再是中文界面文字。
 *
 * 守的是「界面文字」: 写在代码里的标题/标签/按钮/提示。客户数据与模板名(来自库或上传文件, 例如用户姓名、
 * 上传文件名)保持原文, 这里的夹具一律用拉丁字母, 因此「HTML 里找不到汉字」就等于「界面文字全已翻译」。
 * 每个用例都配 zh-CN 阳性对照: 同一棵树切回中文必须能读到中文, 否则「没有汉字」可能只是没渲染出来。
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import ElementPlus from 'element-plus';
import { i18n, loadLocaleModule } from '@/i18n';

const apiGet = vi.fn();
const getAnalysisResults = vi.fn();

vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({
    factoryId: 'FOOD_0000_001',
    factoryType: 'FACTORY',
    businessDomain: 'FACTORY',
    userLevel: 10,
    user: { fullName: 'Mario Rossi', username: 'mrossi' },
    roleMetadata: { displayName: 'Admin' },
    isLiushanmenFactory: false,
  }),
}));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({
    canViewPrice: true,
    canAccess: () => true,
    getPermissionLevel: () => 'rw',
  }),
}));
vi.mock('@/api/request', () => ({ get: (...args: unknown[]) => apiGet(...args) }));
vi.mock('@/api/smartbi/analysisResults', () => ({
  getAnalysisResults: (...a: unknown[]) => getAnalysisResults(...a),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('echarts', () => ({ init: () => ({ setOption: vi.fn(), dispose: vi.fn() }) }));

import DashboardDefault from '../DashboardDefault.vue';
import DashboardAdmin from '../DashboardAdmin.vue';
import TemplateGrid from '@/views/smart-bi/components/TemplateGrid.vue';
import { localizeKpiKey } from '@/views/smart-bi/components/templateKpis';
import { getTemplateTitle, getRequiredFields } from '@/views/smart-bi/composables/useTemplateMap';

const HAN = /\p{Script=Han}/u;
/** 源码里的 HTML 注释会原样进 DOM, 它不是界面文字, 先剥掉 */
const visible = (html: string) => html.replace(/<!--[\s\S]*?-->/g, '');
const OVERVIEW = {
  todayOutput: 12, completedBatches: 3, completionRate: 80, plannedOutput: 20,
  summary: { activeAlerts: 1 },
};

function routeGet(url: string) {
  if (url.endsWith('/reports/dashboard/overview')) return Promise.resolve({ success: true, data: OVERVIEW });
  if (url.endsWith('/reports/dashboard/quality')) {
    return Promise.resolve({ success: true, data: { todayInspections: 2, passRate: 90, failedBatches: 1, totalInspections: 5 } });
  }
  return Promise.resolve({ success: true, data: {} });
}

async function mountHome(component: object) {
  setActivePinia(createPinia());
  const w = mount(component, { global: { plugins: [ElementPlus] } });
  await flushPromises();
  return w;
}

describe('首页正文在 it-IT 下不是中文', () => {
  beforeEach(() => {
    apiGet.mockReset();
    apiGet.mockImplementation((url: string) => routeGet(url));
  });
  afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

  for (const [name, component] of [['DashboardDefault', DashboardDefault], ['DashboardAdmin', DashboardAdmin]] as const) {
    it(`${name}: it-IT 无汉字, 且读得到意大利语标题`, async () => {
      i18n.global.locale.value = 'it-IT';
      const w = await mountHome(component);
      const html = visible(w.html());
      expect(html).toContain('Bentornato, Mario Rossi');
      expect(html.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
    });

    it(`${name}: zh-CN 阳性对照仍是中文`, async () => {
      i18n.global.locale.value = 'zh-CN';
      const w = await mountHome(component);
      expect(w.html()).toContain('欢迎回来，Mario Rossi');
    });
  }

  it('DashboardDefault: en-US 也不是中文', async () => {
    i18n.global.locale.value = 'en-US';
    const w = await mountHome(DashboardDefault);
    expect(w.html()).toContain('Welcome back, Mario Rossi');
    expect(HAN.test(visible(w.html()))).toBe(false);
  });
});

describe('SmartBI 模板分析区块在 it-IT 下不是中文', () => {
  beforeEach(() => {
    getAnalysisResults.mockReset();
    getAnalysisResults.mockResolvedValue({ items: [], missingCodes: [], neverMaterializedCodes: ['monthly_trend', 'top_n_by_dim', 'category_distribution', 'anomaly_detection'] });
  });
  afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

  async function mountGrid() {
    setActivePinia(createPinia());
    const w = mount(TemplateGrid, {
      props: { pageKey: 'dashboard', factoryId: 'FOOD_0000_001' },
      global: { plugins: [ElementPlus] },
    });
    await flushPromises();
    return w;
  }

  it('it-IT: 区块标题、卡片标题、空状态提示全是意大利语', async () => {
    i18n.global.locale.value = 'it-IT';
    await loadLocaleModule('smartbi');
    const w = await mountGrid();
    const html = visible(w.html());
    expect(html).toContain('Analisi predefinite');
    expect(html).toContain('Andamento nel tempo');
    expect(html).toContain('Rilevamento dei valori anomali');
    expect(html.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
  });

  it('zh-CN 阳性对照: 同一区块是中文', async () => {
    i18n.global.locale.value = 'zh-CN';
    const w = await mountGrid();
    expect(w.html()).toContain('模板分析');
    expect(w.html()).toContain('时间趋势');
  });

  it('KPI 标签/所需字段: it-IT 与 en-US 翻译, zh-CN 沿用中文表, 未知键原样返回', async () => {
    await loadLocaleModule('smartbi');
    i18n.global.locale.value = 'it-IT';
    expect(localizeKpiKey('peak_value')).toBe('Picco');
    expect(getRequiredFields('monthly_trend')).toBe('Campo temporale e misura numerica');
    expect(getTemplateTitle('some_unknown_code')).toBe('some_unknown_code');
    expect(localizeKpiKey('someNewKey')).toBe('someNewKey');
    i18n.global.locale.value = 'en-US';
    expect(localizeKpiKey('peakValue')).toBe('Peak');
    i18n.global.locale.value = 'zh-CN';
    expect(localizeKpiKey('peakValue')).toBe('峰值');
  });
});

describe('AI 问答菜单项在 it-IT 下已有翻译', () => {
  it('nav.menu.ai_queries 三个语言都有且互不相同', () => {
    const read = (locale: string) => i18n.global.t('nav.menu.ai_queries', {}, { locale });
    expect(read('zh-CN')).toBe('AI问答');
    expect(read('it-IT')).toBe('Interrogazioni AI');
    expect(read('en-US')).toBe('AI queries');
  });
});
