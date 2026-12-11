/**
 * BI-IT-I18N-R2-1212: 意大利语(it-IT)下, SmartBI 概览页 / 经营分析(财务)页 / 首页角色名 / 品牌副标题
 * 不得再出现写在代码里的中文界面文字。
 *
 * 守的是「界面文字」。数据(工厂名、用户名、产品名、上传文件名)保持原文, 所以夹具里的数据一律用拉丁字母,
 * 「可见文本里找不到汉字」就等于「界面文字全已翻译」。可见文本用 wrapper.text() (不含 data-stat 这类属性)
 * 并剥掉 HTML 注释。每个用例都配 zh-CN 阳性对照, 防止「没有汉字」只是因为没渲染出来。
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import ElementPlus from 'element-plus';
import { i18n, loadLocaleModule } from '@/i18n';

const apiGet = vi.fn();
const authState = { factoryType: 'FACTORY', currentRole: 'department_admin' };

vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({
    factoryId: 'FOOD_0000_001',
    factoryType: authState.factoryType,
    currentRole: authState.currentRole,
    roleMetadata: { displayName: '部门管理员' },
    user: { fullName: 'Mario Rossi', username: 'mrossi' },
    userLevel: 15,
    isLiushanmenFactory: false,
  }),
}));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canViewPrice: true, canAccess: () => true, getPermissionLevel: () => 'rw' }),
}));
vi.mock('@/api/request', () => ({ get: (...args: unknown[]) => apiGet(...args) }));
vi.mock('@/views/smart-bi/components/analysis/pageAiChat', () => ({ usePageAiContexts: vi.fn() }));
vi.mock('echarts', () => ({ init: () => ({ setOption: vi.fn(), dispose: vi.fn() }) }));

import AnalyticsOverview from '@/views/analytics/index.vue';
import TemplateCard from '@/views/smart-bi/components/TemplateCard.vue';
import {
  factoryFinanceOverview, factorySalesOverview, factoryTrendOverview, factoryKpiOverview, fmtCycleMinutes,
} from '@/views/smart-bi/components/analysis/factoryOverviewBullets';
import { roleDisplayName } from '@/utils/roleDisplay';

const HAN = /\p{Script=Han}/u;
const visible = (html: string) => html.replace(/<!--[\s\S]*?-->/g, '');
const stubs = { 'router-link': { template: '<a><slot /></a>' } };

async function mountOverview() {
  setActivePinia(createPinia());
  const w = mount(AnalyticsOverview, { global: { plugins: [ElementPlus], stubs } });
  await flushPromises();
  return w;
}

describe('数据分析中心(概览)在 it-IT 下不是中文', () => {
  beforeEach(() => {
    apiGet.mockReset();
    apiGet.mockResolvedValue({ success: true, data: {} });
    authState.factoryType = 'FACTORY';
  });
  afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

  it('it-IT: 六张卡片、说明、快捷入口都是意大利语', async () => {
    i18n.global.locale.value = 'it-IT';
    const text = visible((await mountOverview()).text());
    for (const word of ['Centro di analisi dei dati', 'Produzione', 'Qualità', 'Magazzino', 'Attrezzature', 'Vendite', 'Costi',
      'Lotti completati', 'Analisi dei trend', 'Dashboard KPI']) {
      expect(text).toContain(word);
    }
    expect(text.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
  });

  it('zh-CN 阳性对照: 同一页是中文', async () => {
    i18n.global.locale.value = 'zh-CN';
    const text = (await mountOverview()).text();
    expect(text).toContain('数据分析中心');
    expect(text).toContain('完成批次');
    expect(text).toContain('销售数据请到「经营分析 › 销售」查看');
  });

  it('it-IT: 餐饮租户提示也是意大利语', async () => {
    authState.factoryType = 'RESTAURANT';
    i18n.global.locale.value = 'it-IT';
    const text = visible((await mountOverview()).text());
    expect(text).toContain('Panoramica operativa della ristorazione non ancora disponibile');
    expect(HAN.test(text)).toBe(false);
  });
});

describe('经营分析概览卡文字(往来/销售/生产/KPI)跟随语言', () => {
  afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

  const sales = {
    orderCount: 5, effectiveOrderCount: 3, cancelledCount: 1, draftCount: 1, rejectedCount: 0, inFlightCount: 2,
    orderAmount: 125000.5, ordersWithoutAmount: 1, firstOrderDate: '2026-01-02', lastOrderDate: '2026-10-31',
    topCustomers: [{ name: 'Rossi Srl', orders: 2, amount: 90000 }],
    topProducts: [{ name: 'FIL20-C', unit: '卷', quantity: 52, amount: 60000 }],
  };
  const all = () => {
    const blocks = [
      factorySalesOverview(sales),
      factorySalesOverview(null),
      factoryFinanceOverview({ accountsReceivable: 1200, accountsPayable: 300, customerPrepayments: 50 }),
      factoryFinanceOverview({ hasArApLedgerEntries: false }),
      factoryTrendOverview({ productionTrend: [{ date: '2026-10-31', value: 3 }], costTrend: [{ date: '2026-10-31', value: 20000 }] },
        [{ productName: 'Ravioli', totalQuantity: 135449.48, unit: '卷' }]),
      factoryTrendOverview(null, null),
      factoryKpiOverview({ unitCost: 3.2, bomVarianceRate: 6, avgCycleTime: 672.54, outputCompletionRate: 88 }),
      factoryKpiOverview(null),
    ];
    return blocks.flatMap(b => [...b.bullets, b.empty ?? '', b.summary, b.dataScope, ...b.unavailableMetrics]).join('\n')
      + '\n' + fmtCycleMinutes(30) + fmtCycleMinutes(672.54);
  };

  it('it-IT: 所有句子、口径、「不能据此推断」清单都没有汉字, 单位「卷」走翻译表', () => {
    i18n.global.locale.value = 'it-IT';
    const text = all();
    expect(text.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
    expect(text).toContain('52 rotolo');
    expect(text).toContain('ordini validi');
    expect(text).toContain('125.000,50 CN¥');
  });

  it('en-US: 同样没有汉字', () => {
    i18n.global.locale.value = 'en-US';
    const text = all();
    expect(text.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
    expect(text).toContain('52 roll');
    expect(text).toContain('CN¥125,000.50');
  });

  it('zh-CN 阳性对照: 原来的中文句子一字不变', () => {
    i18n.global.locale.value = 'zh-CN';
    const text = all();
    expect(text).toContain('有效订单 3 张，订单金额 12.50万元（2026-01-02 至 2026-10-31）');
    expect(text).toContain('金额最高的产品：FIL20-C，52 卷，6.00万元');
    expect(text).toContain('另有已取消 1 张、草稿 1 张，不计入金额');
    expect(text).toContain('BOM 用料偏差 6.00%（目标 ≤5%，超出）');
    expect(text).toContain('11.2 小时');
  });
});

describe('模板卡片里的计量单位(次/卷)走单位翻译', () => {
  afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

  const item = {
    uploadLabel: 'file.xlsx',
    kpiValues: { peakValue: 90, troughValue: 8, peakPeriod: '2026-10-28', troughPeriod: '2026-10-10' },
    analysisResult: { data: { measure: '趟次' } },
    chartConfigs: [],
  };
  async function mountCard() {
    setActivePinia(createPinia());
    const w = mount(TemplateCard, {
      props: { code: 'monthly_trend', status: 'loaded', factsOnly: true, item: item as never },
      global: { plugins: [ElementPlus] },
    });
    await flushPromises();
    return w;
  }

  it('it-IT: 「90 次」写成 90 volte, 不再有汉字单位', async () => {
    i18n.global.locale.value = 'it-IT';
    await loadLocaleModule('smartbi');
    const text = visible((await mountCard()).text());
    expect(text).toContain('90 volte');
    expect(text.match(new RegExp(HAN.source, 'gu')) ?? []).toEqual([]);
  });

  it('zh-CN 阳性对照: 仍是「90 次」', async () => {
    i18n.global.locale.value = 'zh-CN';
    expect((await mountCard()).text()).toContain('90 次');
  });
});

describe('角色名与品牌副标题', () => {
  afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

  it('department_admin: it-IT / en-US 取角色翻译表, zh-CN 原样; 被业务域改写的名字不被覆盖', () => {
    i18n.global.locale.value = 'it-IT';
    expect(roleDisplayName('department_admin', '部门管理员')).toBe('Amministratore di reparto');
    i18n.global.locale.value = 'en-US';
    expect(roleDisplayName('department_admin', '部门管理员')).toBe('Department administrator');
    expect(roleDisplayName('factory_super_admin', '餐饮管理员')).toBe('餐饮管理员');
    i18n.global.locale.value = 'zh-CN';
    expect(roleDisplayName('department_admin', '部门管理员')).toBe('部门管理员');
  });

  it('品牌副标题 key 三语都有且 zh 是白垩纪AI', () => {
    const read = (locale: string) => i18n.global.t('common.brand.factorySubtitle', {}, { locale });
    expect(read('zh-CN')).toBe('白垩纪AI');
    expect(read('it-IT')).toBe('Cretas AI');
    expect(read('en-US')).toBe('Cretas AI');
  });
});
