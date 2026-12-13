import { describe, it, expect, vi, beforeEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { i18n } from '@/i18n';
import { getVisiblePageCodes } from '../../composables/useTemplateMap';

const getAnalysisResults = vi.fn();
const { setOption } = vi.hoisted(() => ({ setOption: vi.fn() }));
vi.mock('@/api/smartbi/analysisResults', () => ({
  getAnalysisResults: (...a: unknown[]) => getAnalysisResults(...a),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));

let domain = 'FACTORY';
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ get businessDomain() { return domain; } }),
}));

import TemplateGrid from '../TemplateGrid.vue';
import TemplateCard from '../TemplateCard.vue';
import MaterializedAnalysisCard from '@/components/smart-bi/MaterializedAnalysisCard.vue';

vi.mock('@/utils/echarts', () => ({ default: { init: () => ({ setOption, dispose: vi.fn() }) } }));

vi.mock('echarts', () => ({
  init: () => ({ setOption, dispose: vi.fn() }),
}));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));

const RESTAURANT_ONLY = [
  'revenue_management_report',
  'stored_value_card_consumption',
  'groupon_channel_breakdown',
];

async function mountGrid(pageKey = 'finance') {
  setActivePinia(createPinia());
  const w = mount(TemplateGrid, {
    props: { pageKey, factoryId: 'LSMDEMO' },
    global: {
      stubs: {
        TemplateCard: { props: ['code'], template: '<div class="card-stub" :data-code="code" />' },
        'el-button': true,
        'el-icon': true,
        Refresh: true,
      },
    },
  });
  await flushPromises();
  return w;
}

const renderedCodes = (w: Awaited<ReturnType<typeof mountGrid>>) =>
  w.findAll('.card-stub').map((c) => c.attributes('data-code'));

describe('getVisiblePageCodes', () => {
  it('FACTORY 不含餐饮专属，保留利润表', () => {
    const codes = getVisiblePageCodes('finance', 'FACTORY');
    for (const c of RESTAURANT_ONLY) expect(codes).not.toContain(c);
    expect(codes).toContain('profit_loss_statement');
  });
  it('RESTAURANT 阴性对照：全部保留', () => {
    expect(getVisiblePageCodes('finance', 'RESTAURANT')).toEqual([
      'profit_loss_statement', ...RESTAURANT_ONLY,
    ]);
  });
});

describe('TemplateGrid 真实组件按业务域过滤', () => {
  beforeEach(() => {
    i18n.global.locale.value = 'zh-CN';
    getAnalysisResults.mockReset();
    getAnalysisResults.mockResolvedValue({ items: [], missingCodes: [], neverMaterializedCodes: [] });
  });

  it('食品工厂：看不到餐饮模板，请求也不带它们', async () => {
    domain = 'FACTORY';
    const w = await mountGrid('finance');
    expect(renderedCodes(w)).toEqual(['profit_loss_statement']);
    expect(getAnalysisResults.mock.calls[0][1]).toEqual(['profit_loss_statement']);
  });

  it('餐饮工厂：仍显示 4 张', async () => {
    domain = 'RESTAURANT';
    const w = await mountGrid('finance');
    expect(renderedCodes(w)).toEqual(['profit_loss_statement', ...RESTAURANT_ONLY]);
  });

  it('dashboard requests full-upload proportions and renders facts from old cached cards', async () => {
    domain = 'FACTORY';
    const base = { uploadId: 1, domain, analysisType: 'materialized', createdAt: null, uploadLabel: null, uploadCreatedAt: null };
    getAnalysisResults.mockResolvedValueOnce({ items: [
      { ...base, templateCode: 'top_n_by_dim', analysisResult: { data: { measure: '用量(卷)', fullTotal: 133 } }, chartConfigs: [],
        kpiValues: { topLabel: 'FIL20-C', topValue: 52, topSharePct: 39.1 }, insights: ['占总量 42.28%，可能断供'] },
      { ...base, templateCode: 'monthly_trend', analysisResult: {}, chartConfigs: [{ yAxis: { name: '和面趟次' } }],
        kpiValues: { peakValue: 90, peakPeriod: '2026-10-28', troughValue: 8, troughPeriod: '2026-10-10', unit: '元' },
        insights: ['没接到单、设备检修或原料没到'] },
    ] });
    const w = mount(TemplateGrid, { props: { pageKey: 'dashboard', factoryId: 'FACTORY-FIXTURE' } });
    await flushPromises();
    expect(getAnalysisResults).toHaveBeenCalledWith('FACTORY-FIXTURE', expect.arrayContaining(['top_n_by_dim']), { dashboardFacts: true });
    expect(w.text()).toContain('FIL20-C排名第一（52 卷），占该表合计 133 卷的 39.10%。');
    expect(w.text()).toContain('峰值 2026-10-28（90 次），谷值 2026-10-10（8 次）。');
    expect(w.text()).not.toMatch(/¥|42\.28%|断供|没接到单|设备检修|原料没到/);
    w.unmount();
  });

  it.each([['销售金额', '¥52'], ['用量（KG）', '52 kg'], ['箱数(箱)', '52 箱'], ['未标单位', '52']])(
    'formats a generic ranking value by the column %s', (measure, formatted) => {
      const item = { uploadId: 1, templateCode: 'top_n_by_dim', domain: 'FACTORY', analysisType: 'materialized',
        analysisResult: { data: { measure } }, chartConfigs: [], kpiValues: { topLabel: 'A', topValue: 52, topSharePct: 42.28 },
        insights: [], createdAt: null, uploadLabel: null, uploadCreatedAt: null };
      const w = mount(TemplateCard, { props: { item, code: 'top_n_by_dim', status: 'loaded', factsOnly: true } });
      expect(w.get('.tpl-insight').text()).toBe(`A排名第一（${formatted}）。`);
      expect(w.text()).not.toContain('42.28');
      w.unmount();
    },
  );

  it.each(['monthly_trend', 'top_n_by_dim'])('shows the server mask instead of a zero chart for %s', async (code) => {
    const item = { uploadId: 1, templateCode: code, domain: 'FACTORY', analysisType: 'materialized',
      amountsHidden: true, analysisResult: {}, chartConfigs: [{ series: [{ data: [null, null] }] }],
      kpiValues: { peakValue: null, topValue: null }, insights: ['销售额 2000 元'],
      createdAt: null, uploadLabel: null, uploadCreatedAt: null };
    setOption.mockClear();
    const w = mount(TemplateCard, { props: { item, code, status: 'loaded', factsOnly: true } });
    await flushPromises();
    expect(w.get('.tpl-insight').text()).toBe('按权限不显示');
    expect(w.find('.tpl-kpi').exists()).toBe(false);
    expect(w.text()).not.toMatch(/暂无数据|2000|¥0/);
    expect(w.find('.tpl-chart').exists()).toBe(false);
    expect(setOption).not.toHaveBeenCalled();
    w.unmount();
  });

  it('clears cached ranking charts on denial and keeps the share-only pie', async () => {
    const result = { code: 'top_n_by_dim', title: '排行', domain: 'FACTORY', schemaVersion: 1,
      data: {}, chartConfig: { series: [{ data: [2000] }] }, kpis: { topValue: 2000 },
      insightText: '销售额 2000 元', createdAt: null };
    const w = mount(MaterializedAnalysisCard, { props: { result } });
    expect(w.text()).toContain('销售额 2000 元');
    setOption.mockClear();
    await w.setProps({ result: { ...result, amountsHidden: true, chartConfig: { series: [{ data: [null] }] },
      kpis: { topValue: null } } });
    expect(w.text()).toContain('按权限不显示');
    expect(w.text()).not.toContain('2000');
    expect(w.find('.mat-card__chart').exists()).toBe(false);
    expect(setOption).not.toHaveBeenCalled();
    const pie = { series: [{ type: 'pie', data: [{ name: '甲', value: 100 }] }] };
    await w.setProps({ result: { ...result, code: 'category_distribution', amountsHidden: true,
      chartConfig: pie, kpis: {} } });
    expect(setOption).toHaveBeenCalledWith(pie, true);
    w.unmount();
  });

  it('shows the empty state for insight-only old caches and retains a measured zero', async () => {
    const item = { uploadId: 1, templateCode: 'top_n_by_dim', domain: 'FACTORY', analysisType: 'materialized',
      analysisResult: { data: { measure: '用量（g）' } }, chartConfigs: [], kpiValues: {},
      insights: ['预计增长 5-10%'], createdAt: null, uploadLabel: null, uploadCreatedAt: null };
    const w = mount(TemplateCard, { props: { item, code: 'top_n_by_dim', status: 'loaded', factsOnly: true } });
    try {
      expect(w.get('.tpl-empty').text()).toBe('暂无数据');
      expect(w.text()).not.toContain('0 g');
      expect(w.text()).not.toContain('5-10%');
      await w.setProps({ item: { ...item, kpiValues: { topLabel: 'Sample', topValue: 0 } } });
      expect(w.get('.tpl-insight').text()).toContain('0 g');
      expect(w.find('.tpl-empty').exists()).toBe(false);
    } finally {
      w.unmount();
    }
  });

  it('keeps full trend labels and displays a repeated insight once', async () => {
    const period = '2026-12-01';
    const item = { uploadId: 1, templateCode: 'monthly_trend', domain: 'FACTORY', analysisType: 'materialized',
      analysisResult: {}, chartConfigs: [{ xAxis: { type: 'category', data: [period] }, series: [{ data: [1420] }] }],
      kpiValues: {}, insights: ['1420 袋', '1420 袋'], createdAt: null, uploadLabel: null, uploadCreatedAt: null };
    setOption.mockClear();
    const w = mount(TemplateCard, { props: { item, code: 'monthly_trend', status: 'loaded' }, attachTo: document.body });
    try {
      await flushPromises();
      expect(w.get('.tpl-insight-text').text()).toBe('1420 袋');
      const option = setOption.mock.lastCall?.[0];
      expect(option?.xAxis.data).toEqual([period]);
      expect(option.xAxis.axisLabel.formatter?.(period) ?? period).toBe(period);
    } finally {
      w.unmount();
    }
  });
});
