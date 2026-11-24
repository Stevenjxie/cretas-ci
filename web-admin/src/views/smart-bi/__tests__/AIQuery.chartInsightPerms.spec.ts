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
let replyBlocks: unknown;
let replyChunk: string | undefined;

type StreamCallbacks = {
  onDataSource?: (source: { uploadId: number; label: string; autoSelected: boolean }) => void;
  onChunk?: (text: string) => void;
  onCharts?: (charts: unknown[]) => Promise<void> | void;
  onDone?: (result: Record<string, unknown>) => Promise<void> | void;
};

const chatAnalysisStreamMock = vi.fn((_params: unknown, cb: StreamCallbacks) => {
  void (async () => {
    if (autoSourceLabel) cb.onDataSource?.({ uploadId: 1, label: autoSourceLabel, autoSelected: true });
    if (replyChunk) cb.onChunk?.(replyChunk);
    const charts = replyCharts ?? [replyChart];
    if (sendChartEvent) await cb.onCharts?.(charts);
    await cb.onDone?.({ success: true, answer: replyAnswer, charts, blocks: replyBlocks });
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
import ChartInsightProvider from '../components/ChartInsightProvider.vue';
import { usePermissionStore } from '@/store/modules/permission';

const globalStubs = {
  UButton: { template: '<button><slot /></button>' },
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
  replyBlocks = undefined;
  replyChunk = undefined;
});

describe('BP 环形图销售收入', () => {
  it.each([
    ['zh-CN', '17.2%', '161.90 万元', '16.2%', '152.00 万元'],
    ['en-US', '17.2%', '1,619,000 CNY', '16.2%', '1,520,000 CNY'],
    ['it-IT', '17,2%', '1.619.000 CNY', '16,2%', '1.520.000 CNY'],
  ])('使用 %s 服务端统一格式渲染正文、图标签、提示框和图下分析', async (locale, share, amount, secondShare, secondAmount) => {
    await setExplicitLocale(locale as 'zh-CN' | 'en-US' | 'it-IT');
    const [series] = WAN_YUAN_PIE.option.series;
    const finding = `酱牛肉 · ${share} (${amount})`;
    const data = [
      { ...series.data[0], shareText: share, amountText: amount, questionShareFinding: finding },
      { ...series.data[1], shareText: secondShare, amountText: secondAmount },
      ...series.data.slice(2),
    ];
    replyChart = {
      ...WAN_YUAN_PIE,
      option: {
        ...WAN_YUAN_PIE.option,
        tooltip: { trigger: 'item', renderMode: 'richText', formatter: '__FMT__question_share_tooltip' },
        series: [{ ...series, data, label: { formatter: '__FMT__question_share_label' } }],
      },
    } as typeof WAN_YUAN_PIE;
    replyAnswer = `${finding} · 卤鸭脖 ${secondShare} (${secondAmount})`;
    const w = await askShareAs('factory_super_admin');
    try {
      expect(w.text().replace(/\u00a0/g, ' ')).toContain(replyAnswer);
      expect(insightText(w)).toContain(finding);
      const [option] = h.setOption.mock.calls.at(-1)!;
      expect(option.series[0].label.formatter({ name: '酱牛肉', data: data[0], percent: 17.24 })).toBe(`酱牛肉\n${share}`);
      expect(option.tooltip.formatter({ name: '酱牛肉', data: data[0] })).toBe(`酱牛肉\n${amount}\n${share}`);
    } finally {
      w.unmount();
      await setExplicitLocale('zh-CN');
    }
  });

  it.each([
    ['en-US', '1,234,500 CNY'],
    ['it-IT', '1.234.500 CNY'],
  ])('把没有预格式化读数的 %s 万元图下金额换成整元', async (locale, amount) => {
    await setExplicitLocale(locale as 'en-US' | 'it-IT');
    const [series] = WAN_YUAN_PIE.option.series;
    replyChart = {
      ...WAN_YUAN_PIE,
      option: { ...WAN_YUAN_PIE.option, series: [{ ...series, data: [
        { name: 'Alpha', value: 123.45 }, { name: 'Beta', value: 76.55 },
      ] }] },
    };
    const w = await askShareAs('factory_super_admin');
    try {
      expect(insightText(w)).toContain(amount);
      expect(insightText(w)).not.toContain('×');
    } finally {
      w.unmount();
      await setExplicitLocale('zh-CN');
    }
  });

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

it.each([undefined, { schema: 2 }, { schema: 1, conclusion: { text: 'broken' }, items: [] }])(
  'shows the Markdown body and copies visible text with unsupported blocks (%j)',
  async (blocks) => {
    replyBlocks = blocks;
    replyAnswer = '## Recorded total\n\n**123 kg**';
    replyChunk = '## Recorded total';
    replyCharts = [];
    const writeText = vi.fn().mockResolvedValue(undefined);
    const original = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
    const wrapper = await askShareAs('factory_super_admin');
    try {
      expect(wrapper.find('[data-testid="ai-answer-blocks"]').exists()).toBe(false);
      expect(wrapper.get('.ai-answer-markdown h2').text()).toBe('Recorded total');
      expect(wrapper.get('.ai-answer-markdown strong').text()).toMatch(/123\s+kg/);
      await wrapper.findAll('[data-testid="aiq-copy"]').at(-1)!.trigger('click');
      expect(writeText).toHaveBeenCalledWith(expect.stringMatching(/^Recorded total\s+123\s+kg$/));
    } finally {
      if (original) Object.defineProperty(navigator, 'clipboard', original);
      else Reflect.deleteProperty(navigator, 'clipboard');
      wrapper.unmount();
    }
  },
);

it('reopens an older structured answer after a second reply and uses the final chart', async () => {
  replyAnswer = '已授权的生产记录';
  replyBlocks = {
    schema: 1, conclusion: { text: '最高 3 kg', emphasis: ['3 kg'] },
    items: [{
      type: 'table', initialView: 'table', tableCollapsed: false, rowCount: 3, previewRows: 3,
      columns: [{ kind: 'text', label: '产品' }, { kind: 'number', label: '生产', unit: 'kg' }],
      rows: [['A01', { value: 1, display: '1' }], ['B02', { value: 2, display: '2' }], ['C03', { value: 3, display: '3' }]],
    }],
  };
  replyChart = {
    type: 'bar', title: '最高 3 kg',
    option: { title: { text: '最高 3 kg', left: 'center' }, xAxis: { type: 'category', data: ['A01', 'B02', 'C03'] },
      series: [{ name: '生产', type: 'bar', data: [1, 2, 3] }] },
  } as unknown as typeof SHARE_PIE;
  const wrapper = await askShareAs('warehouse_manager');
  try {
    replyBlocks = undefined;
    replyCharts = [];
    replyAnswer = '第二条回答';
    const vm = wrapper.vm as unknown as Vm;
    vm.inputQuery = '再看一条生产记录';
    await vm.handleSendMessage();
    await flushPromises();
    const first = wrapper.get('[data-testid="ai-answer-blocks"]');
    expect(first.get('.conclusion strong').text()).toBe('3 kg');
    expect(first.findComponent(ChartInsightProvider).exists()).toBe(false);
    const [chart, table] = first.findAll('.view-switch button');
    await chart!.trigger('click');
    await flushPromises();
    expect(h.setOption.mock.lastCall?.[0].series[0].data).toEqual([1, 2, 3]);
    expect(h.setOption.mock.lastCall?.[0].title.show).toBe(false);
    const insight = first.findComponent(ChartInsightProvider);
    expect(insight.exists()).toBe(true);
    expect(insight.props('perms')).toEqual({ canViewFinance: false });
    expect(insight.props('chart')?.config.series[0]?.data).toEqual([1, 2, 3]);
    await table!.trigger('click');
    expect(first.findComponent(ChartInsightProvider).exists()).toBe(false);
    expect(first.findAll('tbody tr').map(row => row.findAll('td').map(cell => cell.text())))
      .toEqual([['A01', '1'], ['B02', '2'], ['C03', '3']]);
    expect(wrapper.findAll('.ai-answer-markdown').at(-1)?.text()).toContain(replyAnswer);
  } finally {
    wrapper.unmount();
  }
});

it('keeps an accompanying chart and its export for metric-only structured answers', async () => {
  replyBlocks = {
    schema: 1, conclusion: { text: '最高为 3 kg', emphasis: ['3 kg'] },
    items: [{ type: 'metrics', items: [{ label: '最高', display: '3 kg' }] }],
  };
  const wrapper = await askShareAs('factory_super_admin');
  try {
    expect(wrapper.get('[data-testid="answer-metrics"]').text()).toContain('3 kg');
    expect(wrapper.find('.message-chart').exists()).toBe(true);
    expect(wrapper.find('.chart-export-row').exists()).toBe(true);
    expect(h.setOption).toHaveBeenCalledOnce();
  } finally {
    wrapper.unmount();
  }
});

it('keeps each grouped daily chart paired with its table and localized insight', async () => {
  const labels = ['SKU-A', 'SKU-B', 'SKU-C'];
  const high = [300, 301, 302];
  const low = [250, 251, 252];
  const table = (values: number[]) => ({
    type: 'table', rowCount: 3, previewRows: 3, initialView: 'chart', tableCollapsed: false,
    chartRowIndices: [2, 1, 0],
    columns: [{ kind: 'text', label: 'Product' }, { kind: 'number', label: 'Yield', unit: 'kg' }],
    rows: ([2, 1, 0]).map(i => [labels[i], { value: values[i], display: String(values[i]) }]),
  });
  replyBlocks = {
    schema: 1, conclusion: { text: 'Maximum yield · Minimum yield', emphasis: [] },
    items: [table(high), { type: 'details', kind: 'dates', title: 'Dates', items: [] }, table(low)],
  };
  replyCharts = [high, low].map((data, index) => ({
    type: 'bar', title: index === 0 ? 'Maximum yield' : 'Minimum yield',
    option: { title: { text: index === 0 ? 'Maximum yield' : 'Minimum yield' },
      xAxis: { type: 'category', data: labels }, yAxis: { type: 'value', name: 'kg' },
      series: [{ name: 'Yield', type: 'bar', data }] },
  }));
  setExplicitLocale('en-US');
  const wrapper = await askShareAs('warehouse_manager');
  try {
    const [first, second] = wrapper.findAll('[data-testid="answer-table-block"]');
    expect(h.setOption.mock.calls.map(([option]) => [option.title?.text, option.title?.show !== false]).slice(-2)).toEqual([
      ['Maximum yield', true], ['Minimum yield', true],
    ]);
    expect(first!.getComponent(ChartInsightProvider).props('chart')?.config.series[0]?.data).toEqual([302, 301, 300]);
    expect(second!.getComponent(ChartInsightProvider).props('chart')?.config.series[0]?.data).toEqual([252, 251, 250]);
    expect(second!.getComponent(ChartInsightProvider).props('perms')).toEqual({ canViewFinance: false });
    expect(second!.get('.chart-insight-suggestion').text()).toContain('Suggestion');
    setExplicitLocale('it-IT');
    await flushPromises();
    expect(second!.get('.chart-insight-suggestion').text()).toContain('Suggerimento');
    await second!.findAll('.view-switch button')[1]!.trigger('click');
    expect(second!.findComponent(ChartInsightProvider).exists()).toBe(false);
    expect(first!.findComponent(ChartInsightProvider).exists()).toBe(true);
    expect(second!.findAll('tbody tr').map(row => row.findAll('td')[1]?.text())).toEqual(['252', '251', '250']);
  } finally {
    wrapper.unmount();
  }
});
