/**
 * 问题 51 余项 (LSM-COSTBI-Q51-SHARE-TEXT, 11-19 prod F006 实测): AI 问答出图后, 图下分析写
 * 「无成本查看权限」, 登录的是工厂总监 (factory_super_admin)。
 * 根因: AIQuery.vue 两处 ChartInsightProvider 写死 :perms="{ canViewFinance: false }"。
 *
 * 断言跑在真实入口: 挂载 AIQuery → 选数据源 → 发问 → Python 流式回调送回饼图 → 页面上的图下分析。
 * 正向: 有价格查看权限的角色 (工厂总监) 看得到占比和金额; 阴性: 无权角色仍只说排序, 不出 % 和 ¥。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { setExplicitLocale } from '@/i18n/preferences';

const h = vi.hoisted(() => ({
  routeMock: { query: {} as Record<string, string> },
  authState: { factoryId: 'F006', businessDomain: 'FACTORY', user: { id: 1 } } as Record<string, unknown>,
  setOption: vi.fn(),
}));

/** 与 prod 截图同一组读数: C 43.99% / B 28.45% / A 27.56% */
const SHARE_PIE = {
  type: 'pie',
  title: '各产品销售金额占比',
  option: {
    title: { text: '各产品销售金额占比', left: 'center' },
    series: [{
      name: '销售金额',
      type: 'pie',
      data: [
        { name: 'DEMO产品C', value: 4399 },
        { name: 'DEMO产品B', value: 2845 },
        { name: 'DEMO产品A', value: 2756 },
      ],
    }],
  },
};

const WAN_YUAN_PIE = {
  type: 'pie',
  title: '各产品销售收入(万元)占比',
  option: {
    title: { text: '各产品销售收入(万元)占比', left: 'center' },
    legend: { type: 'scroll', bottom: 0 },
    series: [{
      name: '销售收入(万元)', type: 'pie', radius: ['38%', '66%'], center: ['50%', '48%'],
      label: { formatter: '{b}\n{d}%' },
      data: [
        { name: '酱牛肉', value: 161.90 }, { name: '卤鸭脖', value: 152 },
        { name: '产品三', value: 134 }, { name: '产品四', value: 116 },
        { name: '产品五', value: 107 }, { name: '产品六', value: 103 },
        { name: '产品七', value: 92 }, { name: '卤鸭掌', value: 73.22 },
      ],
    }],
  },
};
let replyChart = SHARE_PIE;
let replyCharts: unknown[] | undefined;
let sendChartEvent = true;
const originalAnswer = '按销售金额看，以下是各产品占比。';
let replyAnswer = originalAnswer;
let autoSourceLabel: string | undefined;

type StreamCallbacks = {
  onDataSource?: (source: { uploadId: number; label: string; autoSelected: boolean }) => void;
  onCharts?: (charts: unknown[]) => Promise<void> | void;
  onDone?: (result: Record<string, unknown>) => Promise<void> | void;
};

const chatAnalysisStreamMock = vi.fn((_params: unknown, cb: StreamCallbacks) => {
  void (async () => {
    if (autoSourceLabel) cb.onDataSource?.({ uploadId: 1, label: autoSourceLabel, autoSelected: true });
    const charts = replyCharts ?? [replyChart];
    if (sendChartEvent) await cb.onCharts?.(charts);
    await cb.onDone?.({ success: true, answer: replyAnswer, charts });
  })();
  return { abort: vi.fn() };
});

vi.mock('@/api/smartbi/intent-chat', () => ({
  executeIntent: vi.fn(),
  confirmIntentAction: vi.fn(),
  getPurchaseTaskGrantStatus: vi.fn(),
  fetchCachedXlsx: vi.fn(),
  submitIntentFeedback: vi.fn(async () => true),
}));
vi.mock('@/api/smartbi', () => ({
  chatAnalysis: vi.fn(async () => ({ success: false })),
  chatAnalysisStream: (p: unknown, cb: StreamCallbacks) => chatAnalysisStreamMock(p, cb),
  getUploadHistory: vi.fn(async () => []),
  deduplicateUploads: vi.fn(async () => ({})),
  nl2sql: vi.fn(),
  logFeedback: vi.fn(async () => ({})),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => h.authState }));
vi.mock('vue-router', () => ({
  useRoute: () => h.routeMock,
  useRouter: () => ({ push: vi.fn() }),
}));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: h.setOption, resize: vi.fn(), dispose: vi.fn() }) },
}));
vi.mock('@/composables/useChartResize', () => ({
  useChartResize: () => ({ observe: vi.fn(), disconnect: vi.fn() }),
}));
vi.mock('@/components/smartbi', () => ({ AIInsightPanel: { template: '<div />' } }));
vi.mock('@/components/smartbi/SmartBIEmptyState.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/components/smart-bi/MaterializedAnalysisPanel.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/api/smartbi/materialized', () => ({
  listFactoryTemplates: vi.fn(async () => ({ success: true, templates: [] })),
}));

import AIQuery from '../AIQuery.vue';
import { usePermissionStore } from '@/store/modules/permission';

const globalStubs = {
  'el-button': { emits: ['click'], template: '<button class="el-button" @click="$emit(\'click\')"><slot /></button>' },
  'el-link': { emits: ['click'], template: '<a class="el-link" @click="$emit(\'click\')"><slot /></a>' },
  'el-icon': { template: '<i class="el-icon"><slot /></i>' },
  'el-input': { template: '<input />' },
  'el-autocomplete': { template: '<div class="el-autocomplete"><slot :item="{ value: \'x\' }" /></div>' },
  'el-tag': { template: '<span class="el-tag"><slot /></span>' },
  'el-tooltip': { template: '<div><slot /></div>' },
  'el-table': { template: '<table class="el-table"><slot /></table>' },
  'el-table-column': { template: '<th />' },
  'el-select': { template: '<select><slot /></select>' },
  'el-option': { template: '<option><slot /></option>' },
  'el-switch': { template: '<input type="checkbox" />' },
  'el-empty': { template: '<div><slot /></div>' },
  'el-alert': { props: ['title'], template: '<div class="el-alert">{{ title }}<slot /></div>' },
  'el-segmented': { template: '<div />' },
};

interface Vm {
  inputQuery: string;
  selectedUploadId: number | null;
  handleSendMessage: () => Promise<void>;
}

async function askShareAs(role: string): Promise<VueWrapper> {
  usePermissionStore().setRole(role, 'F006', 'FACTORY', 1, { skipDbLoad: true });
  const w = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  await flushPromises();
  const vm = w.vm as unknown as Vm;
  vm.selectedUploadId = 1;
  await flushPromises();
  vm.inputQuery = '各产品的销售额占比是多少？用图表展示';
  await vm.handleSendMessage();
  await flushPromises();
  await flushPromises();
  return w;
}

function insightText(w: VueWrapper): string {
  const findings = w.findAll('.chart-insight-finding');
  expect(findings.length).toBeGreaterThan(0); // 必然出现: 饼图下一定有一句分析
  return findings.map((f) => f.text()).join('\n');
}

beforeEach(() => {
  setActivePinia(createPinia());
  sessionStorage.clear();
  chatAnalysisStreamMock.mockClear();
  h.setOption.mockClear();
  replyChart = SHARE_PIE;
  replyCharts = undefined;
  sendChartEvent = true;
  replyAnswer = originalAnswer;
  autoSourceLabel = undefined;
});

describe('BP 环形图销售收入', () => {
  it('给标题和底部图例留出独立区域，原始图表数据照常送入 ECharts', async () => {
    replyChart = WAN_YUAN_PIE;
    await askShareAs('factory_super_admin');
    expect(h.setOption).toHaveBeenCalledWith(expect.objectContaining({
      title: WAN_YUAN_PIE.option.title,
      legend: WAN_YUAN_PIE.option.legend,
      series: [expect.objectContaining({
        top: 48, bottom: 30, center: ['50%', '50%'], data: WAN_YUAN_PIE.option.series[0].data,
      })],
    }));
  });

  it('页脚保留原表的万元口径和小数精度', async () => {
    replyChart = WAN_YUAN_PIE;
    const w = await askShareAs('factory_super_admin');
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
    const text = insightText(w);
    expect(text).toContain('酱牛肉占17.2%（161.90 万元）');
    expect(text).toContain('前3项合计占47.7%，其余5项占52.3%');
    expect(text).not.toContain('¥');
    const footer = w.get('.chart-insight-container').text();
    expect(footer).not.toMatch(/数据驱动|各项较分散|一起看比只盯一项/);
    expect(w.get('.chart-insight-suggestion').text()).toContain('酱牛肉和卤鸭脖合计占33.4%，先从这两项核对本期订单的销量和成交单价');
  });

  it('饼图没有切片时只展示正文，不生成图或读数', async () => {
    replyChart = {
      ...WAN_YUAN_PIE,
      option: { ...WAN_YUAN_PIE.option, series: [{ ...WAN_YUAN_PIE.option.series[0], data: [] }] },
    };
    const w = await askShareAs('factory_super_admin');
    expect(h.setOption).not.toHaveBeenCalled();
    expect(w.find('.message-chart').exists()).toBe(false);
    expect(w.text()).toContain('按销售金额看，以下是各产品占比。');
    expect(w.find('.chart-insight-finding').exists()).toBe(false);
    expect(w.find('.chart-insight-suggestion').exists()).toBe(false);
  });

  it('万元列仍受价格查看权限控制', async () => {
    replyChart = WAN_YUAN_PIE;
    const text = insightText(await askShareAs('warehouse_manager'));
    expect(text).toContain('酱牛肉是最大一项');
    expect(text).toContain('无成本查看权限');
    expect(text).not.toMatch(/161\.90|万元|¥/);
  });
});

function bar(labels: string[], name: string) {
  return {
    type: 'bar',
    option: { xAxis: { type: 'category', name, data: labels, axisLabel: { interval: 0 } },
      yAxis: { type: 'value' },
      series: [{ name: '产量 kg', type: 'bar', data: labels.map((_, i) => 300 + i) }] },
  };
}

it.each([
  ['常量分类', ['A01', 'A01', 'A01'], '产品'],
  ['变化的单位列', ['kg', 'g', 't'], '计量单位'],
] as const)('拒绝%s，同时真实回答正文保留换行', async (_, labels, column) => {
  replyCharts = [bar([...labels], column)];
  replyAnswer = '以下是数据结果。\n请核对产品。';
  const w = await askShareAs('factory_super_admin');
  expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
  expect(w.findAll('.message-text.markdown-body').at(-1)?.find('br').exists()).toBe(true);
  expect(w.find('.message-chart').exists()).toBe(false);
  expect(w.find('.chart-insight-finding').exists()).toBe(false);
  expect(h.setOption).not.toHaveBeenCalled();
});

it('done-only SSE 跳过无效图、画出真实分类并启用标签避让', async () => {
  sendChartEvent = false;
  const labels = Array.from({ length: 12 }, (_, i) => `2026-10-${10 + i}`);
  replyCharts = [bar(['kg', 'kg'], '单位'), bar(labels, '日期')];
  const w = await askShareAs('factory_super_admin');
  expect(w.find('.message-chart').exists()).toBe(true);
  expect(w.find('.chart-insight-finding').exists()).toBe(true);
  expect(h.setOption).toHaveBeenCalledOnce();
  expect(h.setOption).toHaveBeenCalledWith(expect.objectContaining({
    xAxis: expect.objectContaining({ data: labels, axisLabel: expect.objectContaining({ interval: 'auto', hideOverlap: true }) }),
    series: [expect.objectContaining({ data: labels.map((_, i) => 300 + i), labelLayout: { hideOverlap: true } })],
  }));
});
afterEach(() => {
  setExplicitLocale(undefined);
  document.body.innerHTML = '';
});

it('保留问数页中文图下洞察的原始文案', async () => {
  setExplicitLocale('zh-CN');
  const wrapper = await askShareAs('factory_super_admin');
  expect({ finding: insightText(wrapper), suggestion: wrapper.get('.chart-insight-suggestion').text() })
    .toMatchInlineSnapshot(`
      {
        "finding": "DEMO产品C占44.0%（¥4,399），是最大一项；其次DEMO产品B28.4%、DEMO产品A27.6%。",
        "suggestion": "建议：DEMO产品C占合计的44.0%，先从这一项核对本期订单的销量和成交单价，确认销售额主要来自哪些订单。",
      }
    `);
  wrapper.unmount();
});

it('re-renders the mounted Ask Data insight when the interface language changes', async () => {
  replyChart = {
    ...SHARE_PIE,
    option: {
      ...SHARE_PIE.option,
      series: [{
        ...SHARE_PIE.option.series[0],
        data: [{ name: 'SKU-C', value: 4399 }, { name: 'SKU-B', value: 2845 }, { name: 'SKU-A', value: 2756 }],
      }],
    },
  };
  const wrapper = await askShareAs('factory_super_admin');
  expect(insightText(wrapper)).toContain('SKU-C占44.0%（¥4,399）');

  for (const [locale, shares, amount, suggestion] of [
    ['en-US', ['44.0%', '28.4%', '27.6%'], 'CN¥4,399', 'Suggestion: SKU-C accounts for 44.0% of the total.'],
    ['it-IT', ['44,0%', '28,4%', '27,6%'], '4399 CN¥', 'Suggerimento: SKU-C rappresenta il 44,0% del totale.'],
  ] as const) {
    setExplicitLocale(locale);
    await flushPromises();
    const finding = insightText(wrapper);
    const advice = wrapper.get('.chart-insight-suggestion').text();
    expect(finding.match(/\d+[.,]\d+%/g)).toEqual(shares);
    expect(finding).toContain(amount);
    expect(advice).toContain(suggestion);
    expect(finding + advice).not.toMatch(/[\p{Script=Han}{}]|%%/u);
  }
  expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
  wrapper.unmount();
});

it.each([
  ['zh-CN', '数据源：产品毛利'],
  ['en-US', 'Data source: 产品毛利'],
  ['it-IT', 'Fonte dati: 产品毛利'],
] as const)('renders a separate source label next to the answer (%s)', async (locale, label) => {
  setExplicitLocale(locale);
  autoSourceLabel = '产品毛利';
  const wrapper = await askShareAs('factory_super_admin');
  expect(wrapper.get('[data-testid="aiq-auto-source"]').text()).toBe(label);
  expect(wrapper.findAll('.message-text.markdown-body').at(-1)?.text()).toBe('按销售金额看，以下是各产品占比。');
  wrapper.unmount();
});

describe('AI 问答图下分析按权限配置判可见 (问题 51 余项)', () => {
  it('工厂总监 (factory_super_admin, 有价格查看权限): 图下分析出占比与金额, 不写「无成本查看权限」', async () => {
    const w = await askShareAs('factory_super_admin');
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
    const text = insightText(w);
    expect(text).not.toContain('无成本查看权限');
    expect(text).toContain('DEMO产品C占44.0%');
    expect(text).toContain('¥');
  });

  it('阴性对照: 无价格查看权限的角色 (warehouse_manager) 仍只说排序, 不出 % 和 ¥', async () => {
    expect(usePermissionStore().canViewPrice).toBe(false);
    const w = await askShareAs('warehouse_manager');
    expect(usePermissionStore().canViewPrice).toBe(false);
    const text = insightText(w);
    expect(text).toContain('无成本查看权限');
    expect(text).toContain('DEMO产品C是最大一项');
    expect(text.replace('（无成本查看权限，不显示金额和占比）', '')).not.toMatch(/[%¥]/);
  });
});
