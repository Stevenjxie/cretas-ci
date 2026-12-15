/**
 * 问题 51 余项 (LSM-COSTBI-Q51-SHARE-TEXT, 11-19 prod F006 实测): AI 问答出图后, 图下分析写
 * 「无成本查看权限」, 登录的是工厂总监 (factory_super_admin)。
 * 根因: AIQuery.vue 两处 ChartInsightProvider 写死 :perms="{ canViewFinance: false }"。
 *
 * 断言跑在真实入口: 挂载 AIQuery → 选数据源 → 发问 → Python 流式回调送回饼图 → 页面上的图下分析。
 * 服务端图表事实通过 HTTP 响应夹具提供，页面负责显示权限状态与当前语言。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { setExplicitLocale } from '@/i18n/preferences';
import uploadTimeSeries from '../../../../tests/ask-format/fixtures/upload-time-series.json';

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
let replyCacheToken: string | undefined;
let replySuccess: boolean;
let replyIncomplete: boolean;
let replyIncompleteReason: string | undefined;
let replyUploadChoices: number[] | undefined;
let replyLogId: number | undefined;
let beforeDone: (() => Promise<void>) | undefined;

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
    await beforeDone?.();
    await cb.onDone?.({ success: replySuccess, incomplete: replyIncomplete,
      incompleteReason: replyIncompleteReason, uploadChoices: replyUploadChoices, log_id: replyLogId,
      answer: replyAnswer, charts, blocks: replyBlocks, cacheToken: replyCacheToken });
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
  deduplicateUploads: vi.fn((uploads: unknown[]) => uploads),
  logFeedback: vi.fn(async () => true),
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
import { getUploadHistory, logFeedback, type UploadHistoryItem } from '@/api/smartbi';
import { listFactoryTemplates } from '@/api/smartbi/materialized';
import { executeIntent } from '@/api/smartbi/intent-chat';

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
  'el-select': {
    emits: ['update:modelValue'],
    template: '<select @change="$emit(\'update:modelValue\', Number($event.target.value))"><slot /></select>',
  },
  'el-option': { props: ['value'], template: '<option :value="value"><slot /></option>' },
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

it.each([true, false])('sends only the preceding rendered chart from the selected Ask session (%s)', async visible => {
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  replyCharts = visible ? [{
    type: 'bar',
    title: '十月销售额',
    option: {
      xAxis: { type: 'category', name: '渠道', data: ['门店', '网店'] },
      yAxis: { type: 'value' },
      series: [{ name: '销售额', type: 'bar', data: [1200, 1234] }],
    },
  }] : [];
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  const vm = wrapper.vm as unknown as Vm;
  try {
    await flushPromises();
    vm.selectedUploadId = 5246;
    await flushPromises();
    vm.inputQuery = '画一张十月销售额的渠道图';
    await vm.handleSendMessage();
    await flushPromises();
    const first = chatAnalysisStreamMock.mock.lastCall?.[0] as { sessionId: string };
    expect(h.setOption.mock.calls.length > 0).toBe(visible);
    vm.inputQuery = '上张图里渠道指的是什么？';
    await vm.handleSendMessage();
    await flushPromises();
    const context = {
      session_id: first.sessionId,
      upload_id: 5246,
      ...(visible ? { chart: { dimension: '渠道', categories: ['门店', '网店'],
        series: [{ name: '销售额', values: [1200, 1234] }] } } : {}),
    };
    expect(chatAnalysisStreamMock).toHaveBeenLastCalledWith(expect.objectContaining({
      query: '上张图里渠道指的是什么？', sessionId: first.sessionId, chartContext: context,
    }), expect.any(Object));
  } finally {
    wrapper.unmount();
  }
});

it.each([true, false])('sends askChartContext to the Java entry only after a rendered chart (%s)', async visible => {
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  const chartConfig = {
    type: 'bar',
    title: '十月销售额',
    option: {
      xAxis: { type: 'category', name: '渠道', data: ['门店', '网店'] },
      yAxis: { type: 'value' },
      series: [{ name: '销售额', type: 'bar', data: [1200, 1234] }],
    },
  };
  vi.mocked(executeIntent).mockReset();
  vi.mocked(executeIntent).mockResolvedValue({
    status: 'COMPLETED', intentRecognized: true, intentCode: 'REPORT_SALES_MARGIN_SUMMARY',
    intentName: '销售汇总', message: '十月销售额如下。', formattedText: '十月销售额如下。',
    resultData: visible ? { chartConfig } : { total: 2434 },
  } as never);
  h.setOption.mockClear();
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  const vm = wrapper.vm as unknown as Vm;
  try {
    await flushPromises();
    vm.inputQuery = '画一张十月销售额的渠道图';
    await vm.handleSendMessage();
    await flushPromises();
    expect(executeIntent).toHaveBeenCalledTimes(1);
    expect(h.setOption.mock.calls.length > 0).toBe(visible);
    vm.inputQuery = '上张图里渠道指的是什么？';
    await vm.handleSendMessage();
    await flushPromises();
    expect(executeIntent).toHaveBeenCalledTimes(2);
    const options = vi.mocked(executeIntent).mock.lastCall?.[2] as { sessionId: string; context?: Record<string, unknown> };
    if (visible) {
      expect(options.context?.askChartContext).toEqual({
        session_id: options.sessionId, upload_id: null,
        chart: { dimension: '渠道', categories: ['门店', '网店'], series: [{ name: '销售额', values: [1200, 1234] }] },
      });
    } else {
      expect(options.context?.askChartContext).toBeUndefined();
    }
  } finally {
    wrapper.unmount();
    vi.mocked(executeIntent).mockReset();
  }
});

it('sends askChartContext after a Java-rendered chart when 全部数据 has uploads', async () => {
  // 有上传表、停在「全部数据」: Java 画的图也要作为上一张图带回 Java, 不能掉进自动选表。
  h.authState.user = { id: 1, factoryType: 'FACTORY' };
  vi.mocked(getUploadHistory).mockResolvedValueOnce({ success: true, data: [
    { id: 5246, fileName: '八款产品.xlsx', rowCount: 8, status: 'COMPLETED', createdAt: '2026-11-01' } as UploadHistoryItem,
  ] });
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  const chartConfig = {
    type: 'bar',
    title: '十月销售额',
    option: {
      xAxis: { type: 'category', name: '渠道', data: ['门店', '网店'] },
      yAxis: { type: 'value' },
      series: [{ name: '销售额', type: 'bar', data: [1200, 1234] }],
    },
  };
  vi.mocked(executeIntent).mockReset();
  vi.mocked(executeIntent).mockResolvedValue({
    status: 'COMPLETED', intentRecognized: true, intentCode: 'REPORT_SALES_MARGIN_SUMMARY',
    intentName: '销售汇总', message: '十月销售额如下。', formattedText: '十月销售额如下。',
    resultData: { chartConfig },
  } as never);
  chatAnalysisStreamMock.mockClear();
  h.setOption.mockClear();
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  const vm = wrapper.vm as unknown as Vm;
  try {
    await flushPromises();
    // 阳性前提: 确实有上传表可供自动选表, 否则这条测不到要守的分支。
    expect(wrapper.get<HTMLSelectElement>('select.data-source-select').element.options.length).toBeGreaterThan(1);
    vm.inputQuery = '画一张十月销售额的渠道图';
    await vm.handleSendMessage();
    await flushPromises();
    expect(executeIntent).toHaveBeenCalledTimes(1);
    expect(h.setOption.mock.calls.length).toBeGreaterThan(0);
    vm.inputQuery = '上张图里渠道指的是什么？';
    await vm.handleSendMessage();
    await flushPromises();
    expect(executeIntent).toHaveBeenCalledTimes(2);
    const options = vi.mocked(executeIntent).mock.lastCall?.[2] as { sessionId: string; context?: Record<string, unknown> };
    expect(options.context?.askChartContext).toEqual({
      session_id: options.sessionId, upload_id: null,
      chart: { dimension: '渠道', categories: ['门店', '网店'], series: [{ name: '销售额', values: [1200, 1234] }] },
    });
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
  } finally {
    wrapper.unmount();
    vi.mocked(executeIntent).mockReset();
  }
});

it.each([true, false])('keeps an unbound Java clarification on the page, including KB abstention (%s)', async cannotConfirm => {
  h.authState.user = { id: 1, factoryType: 'FACTORY' };
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  vi.mocked(getUploadHistory).mockResolvedValueOnce({ success: true, data: [
    { id: 5246, fileName: '八款产品.xlsx', rowCount: 8, status: 'COMPLETED', createdAt: '2026-11-01' } as UploadHistoryItem,
  ] });
  const notice = '知识库中没有找到这个问题的确切依据';
  const outcome = cannotConfirm ? { kbOutcome: 'cannot_confirm' } : {};
  vi.mocked(executeIntent).mockResolvedValueOnce({
    status: 'NEED_CLARIFICATION', intentRecognized: false, intentCode: null, intentName: null,
    // B643: 服务端在知识库无依据时不再附业务候选 (桩跟着线上形状走); 没认出的普通澄清仍带候选并续接。
    message: cannotConfirm ? `${notice}，无法确认。请核对名称或编号后重新提问，或查阅官方原文。` : '请补充要查询的内容。',
    formattedText: '',
    suggestedActions: cannotConfirm ? [] : [{ actionCode: 'SELECT_INTENT', actionName: '查询当前库存' }],
    ...outcome,
  });
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  try {
    await flushPromises();
    const vm = wrapper.vm as unknown as Vm;
    vm.inputQuery = '请帮我查询相关内容';
    await vm.handleSendMessage();
    await flushPromises();

    expect(executeIntent).toHaveBeenCalledOnce();
    // 主线 473ded2e96: 没绑定的 Java 澄清 (含知识库无依据) 都不续接上传分析。
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    if (cannotConfirm) {
      expect(wrapper.findAll('[data-testid="aiq-assistant-body"]').at(-1)?.text()).toContain(notice);
      // B643: 无依据是终态说明, 不出无关候选 (带候选时按钮照常渲染的对照在 AIQuery.unrecognizedKbStop.spec.ts)。
      expect(wrapper.find('[data-testid="suggested-action-0"]').exists()).toBe(false);
    } else {
      expect(wrapper.findAll('[data-testid="aiq-assistant-body"]').at(-1)?.text()).toContain('请补充要查询的内容。');
      expect(wrapper.get('[data-testid="suggested-action-0"]').text()).toBe('查询当前库存');
    }
  } finally {
    wrapper.unmount();
    vi.mocked(executeIntent).mockReset();
  }
});

it('B629 offers each accessible source once and never reasks a consult question in operate mode', async () => {
  h.authState.user = { id: 1, factoryType: 'FACTORY' };
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  vi.mocked(getUploadHistory).mockResolvedValueOnce({ success: true, data: [
    { id: 77, fileName: 'a.xlsx', status: 'COMPLETED' },
    { id: 88, fileName: 'b.xlsx', status: 'COMPLETED' },
  ] as UploadHistoryItem[] });
  vi.mocked(executeIntent).mockResolvedValueOnce({
    status: 'NO_MATCH', intentRecognized: false, intentCode: null,
    intentName: null, message: '', formattedText: '',
  });
  replySuccess = false;
  replyIncompleteReason = 'choose_upload';
  replyUploadChoices = [88, 77, 88];
  replyCharts = [];
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs } });
  try {
    await flushPromises();
    const vm = wrapper.vm as unknown as Vm & { activeAiTab: string };
    vm.inputQuery = 'Show sales';
    await vm.handleSendMessage();
    await flushPromises();
    expect.soft(wrapper.findAll('button.upload-choice')).toHaveLength(2);
    vm.activeAiTab = 'operate';
    await flushPromises();
    expect(wrapper.findAll('button.upload-choice')).toHaveLength(0);
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
  } finally {
    wrapper.unmount();
  }
});

it('reasks the same question for the clicked upload ID even when sheets share a name', async () => {
  h.authState.user = { id: 1, factoryType: 'FACTORY' };
  vi.mocked(getUploadHistory).mockResolvedValueOnce({ success: true, data: [
    { id: 5246, sheetName: '日汇总', fileName: '10月.xlsx', status: 'COMPLETED' },
    { id: 5555, sheetName: '日汇总', fileName: '11月.xlsx', status: 'COMPLETED' },
  ] as UploadHistoryItem[] });
  vi.mocked(executeIntent).mockResolvedValueOnce({
    status: 'NO_MATCH', intentRecognized: false, intentCode: null,
    intentName: null, message: '', formattedText: '',
  });
  replySuccess = false;
  replyIncompleteReason = 'choose_upload';
  replyUploadChoices = [5555, 5246, 9999];
  replyCharts = [];
  replyAnswer = '请选择上传表。';
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs } });
  try {
    const question = '各产品实产数量是多少？';
    await flushPromises();
    const vm = wrapper.vm as unknown as Vm;
    vm.inputQuery = question;
    await vm.handleSendMessage();
    await flushPromises();
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    expect(chatAnalysisStreamMock.mock.lastCall?.[0]).toMatchObject({ query: question, autoSelectUpload: true });
    const buttons = wrapper.findAll('button.upload-choice');
    expect(buttons.map(button => button.text())).toEqual(['11月.xlsx · 日汇总', '10月.xlsx · 日汇总']);
    replySuccess = true;
    replyIncompleteReason = undefined;
    replyUploadChoices = undefined;
    await buttons[0]!.trigger('click');
    await flushPromises();
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(2);
    expect(chatAnalysisStreamMock.mock.lastCall?.[0]).toMatchObject({
      query: question, uploadId: '5555', uploadExplicitlySelected: true,
    });
    expect(chatAnalysisStreamMock.mock.lastCall?.[0]).not.toHaveProperty('autoSelectUpload');
    expect(wrapper.findAll('button.upload-choice')).toHaveLength(0);
  } finally {
    wrapper.unmount();
  }
});

it.each([false, true])('marks an upload as explicit only after user selection (restaurant default: %s)', async restaurant => {
  h.authState.user = { id: 1, factoryType: restaurant ? 'RESTAURANT' : 'FACTORY' };
  vi.mocked(getUploadHistory).mockResolvedValueOnce({ success: true, data: [
    { id: 5246, fileName: '八款产品.xlsx', rowCount: 8, status: 'COMPLETED', createdAt: '2026-11-01' } as UploadHistoryItem,
    { id: 5555, fileName: '对照表.xlsx', rowCount: 2, status: 'COMPLETED', createdAt: '2026-10-01' } as UploadHistoryItem,
  ] });
  vi.mocked(executeIntent).mockClear();
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  const w = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  const vm = w.vm as unknown as Vm;
  const send = async (query: string) => {
    vm.inputQuery = query;
    await vm.handleSendMessage();
    await flushPromises();
  };
  try {
    await flushPromises();
    if (!restaurant) {
      vi.mocked(executeIntent).mockResolvedValueOnce({
        status: 'NEED_CLARIFICATION', intentRecognized: false, intentCode: null,
        intentName: null, message: '', formattedText: '',
      });
    }
    await send('结合销售收入和销量分析贡献');
    if (restaurant) {
      expect(executeIntent).not.toHaveBeenCalled();
      expect(chatAnalysisStreamMock).toHaveBeenLastCalledWith(expect.objectContaining({
        uploadId: '5246', uploadExplicitlySelected: false, sourceScope: 'default_upload',
      }), expect.any(Object));
    } else {
      expect(executeIntent).toHaveBeenCalledOnce();
      expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    }
    vi.mocked(executeIntent).mockReset();

    const select = async (id: string) => {
      const picker = w.get<HTMLSelectElement>('select.data-source-select');
      picker.element.value = id;
      await picker.trigger('change');
      await flushPromises();
    };
    await select('5246');
    replyAnswer = '本表第一轮读数1619。';
    await send('请修改上述图表为可按销量比较的图');
    expect(chatAnalysisStreamMock).toHaveBeenLastCalledWith(expect.objectContaining({
      uploadId: '5246', uploadExplicitlySelected: true, history: undefined,
    }), expect.any(Object));
    expect(executeIntent).not.toHaveBeenCalled();

    replyAnswer = '本表第二轮读数217。';
    await send('再看销量');
    await select('5555');
    replyAnswer = '其他表读数790015。';
    await send('对照表数据');
    await select('5246');
    await send('请沿用第一轮的数');
    expect(chatAnalysisStreamMock.mock.lastCall?.[0]).toEqual(expect.objectContaining({
      history: [
        { role: 'user', content: '请修改上述图表为可按销量比较的图', upload_id: 5246 },
        { role: 'assistant', content: '本表第一轮读数1619。', upload_id: 5246 },
        { role: 'user', content: '再看销量', upload_id: 5246 },
        { role: 'assistant', content: '本表第二轮读数217。', upload_id: 5246 },
      ],
    }));
  } finally {
    w.unmount();
    h.authState.user = { id: 1 };
  }
});

async function askShareAs(role: string, selectUpload = true): Promise<VueWrapper> {
  usePermissionStore().setRole(role, 'F006', 'FACTORY', 1, { skipDbLoad: true });
  const w = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  await flushPromises();
  const vm = w.vm as unknown as Vm;
  if (selectUpload) vm.selectedUploadId = 1;
  await flushPromises();
  vm.inputQuery = '各产品的销售额占比是多少？用图表展示';
  await vm.handleSendMessage();
  await flushPromises();
  await settleChartFacts();
  return w;
}

function insightText(w: VueWrapper): string {
  const findings = w.findAll('.chart-insight-finding');
  expect(findings.length).toBeGreaterThan(0); // 必然出现: 饼图下一定有一句分析
  return findings.map((f) => f.text()).join('\n');
}

it('shows recommendations only before the first turn and sends the template code only on click', async () => {
  vi.mocked(listFactoryTemplates).mockResolvedValueOnce({
    success: true,
    factoryId: 'F006',
    count: 1,
    templates: [{ code: 'top_n_by_dim', title: '旧模板标题', isRecommended: true, materializationCount: 1 }],
  });
  replyCharts = [{
    ...SHARE_PIE,
    template_scope: { dimension: '规格', measure: '销量' },
  }];
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  const w = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  try {
    await flushPromises();
    const vm = w.vm as unknown as Vm;
    vm.selectedUploadId = 1;
    await flushPromises();
    const chip = w.get('.recommend-chip');
    expect(chip.text()).toBe('排名前几');
    await chip.trigger('click');
    await flushPromises();
    expect(chatAnalysisStreamMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ query: '排名前几', templateCode: 'top_n_by_dim' }), expect.any(Object),
    );
    expect(w.get('.chart-template-scope').text()).toBe('按「规格」统计，指标为「销量」。');
    expect(w.find('.recommend-chip').exists()).toBe(false);
    vm.inputQuery = '排名前几';
    await vm.handleSendMessage();
    expect(chatAnalysisStreamMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ query: '排名前几', templateCode: undefined }), expect.any(Object),
    );
  } finally {
    w.unmount();
  }
});

const fetchChartFacts = vi.fn<typeof fetch>();
type FactRequest = {
  permission_tier: string;
  series_labels: string[];
  series_values: number[];
  locale?: string;
  dataset_id?: number;
};
const settleChartFacts = async () => {
  await new Promise(resolve => setTimeout(resolve, 75));
  await flushPromises();
};

const chartFactReplies: Array<{ finding: string; suggestion?: string }> = [];
function replyWithChartFact(finding: string, suggestion?: string) {
  chartFactReplies.push({ finding, suggestion });
}

it('shows the verified chart finding for allowed amounts and clears it on role change', async () => {
  replyWithChartFact('营收合计 · DEMO产品C占44.0%。');
  const visible = await askShareAs('factory_super_admin');
  try {
    expect(insightText(visible)).toContain('DEMO产品C占44.0%');
    const requests = fetchChartFacts.mock.calls.filter(([url]) => String(url).endsWith('/chart-insight'));
    expect(requests).toHaveLength(1);
    expect(JSON.parse(String(requests[0][1]?.body))).toMatchObject({
      factory_id: 'F006', series_values: [4399, 2845, 2756], dataset_id: 1, y_metric: 'other',
    });
    usePermissionStore().setRole('warehouse_manager', 'F006', 'FACTORY', 1, { skipDbLoad: true });
    await flushPromises();
    expect(visible.find('.chart-insight-finding').exists()).toBe(false);
    await settleChartFacts();
    expect(visible.find('.chart-insight-finding').exists()).toBe(false);
    expect(visible.findComponent(ChartInsightProvider).props('hidePermissionDenied')).toBe(true);
    expect(visible.text()).not.toContain('当前账号无法查看这张图的分析');
  } finally {
    visible.unmount();
  }
});

it.each(['blocks', 'multiple'] as const)('keeps refused %s chart findings silent', async (surface) => {
  if (surface === 'blocks') {
    replyBlocks = {
      schema: 1, conclusion: { text: '可见问数正文', emphasis: [] },
      items: [{ type: 'table', initialView: 'chart', tableCollapsed: false, rowCount: 3, previewRows: 3,
        chartRowIndices: [0, 1, 2], columns: [{ kind: 'text', label: '产品' }, { kind: 'number', label: '销售额' }],
        rows: SHARE_PIE.option.series[0].data.map(row => [row.name, { value: row.value, display: String(row.value) }]),
      }],
    };
  } else {
    vi.mocked(executeIntent).mockResolvedValueOnce({
      status: 'COMPLETED', intentRecognized: true, intentCode: 'FIND_SAMPLE', intentName: '合成图',
      message: '可见问数正文', formattedText: '', resultData: { charts: [SHARE_PIE, WAN_YUAN_PIE] },
    });
  }
  const wrapper = await askShareAs('warehouse_manager', surface === 'blocks');
  try {
    const charts = wrapper.findAllComponents(ChartInsightProvider);
    expect(charts).toHaveLength(surface === 'blocks' ? 1 : 2);
    expect(fetchChartFacts.mock.calls.filter(([url]) => String(url).endsWith('/chart-insight'))).toHaveLength(surface === 'blocks' ? 1 : 0);
    for (const chart of charts) {
      expect(chart.props('hidePermissionDenied')).toBe(true);
      expect(chart.find('[role="status"]').exists()).toBe(false);
      expect(chart.find('.chart-insight-finding').exists()).toBe(false);
    }
  } finally {
    wrapper.unmount();
  }
});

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
  replyCacheToken = undefined;
  replySuccess = true;
  replyIncomplete = false;
  replyIncompleteReason = undefined;
  replyUploadChoices = undefined;
  replyLogId = undefined;
  beforeDone = undefined;
  vi.mocked(logFeedback).mockReset().mockResolvedValue(true);
  chartFactReplies.length = 0;
  fetchChartFacts.mockReset().mockImplementation(async (url, init) => {
    if (!String(url).endsWith('/chart-insight')) return Response.json({});
    const req = JSON.parse(String(init?.body)) as FactRequest;
    const [label] = req.series_labels;
    if (req.permission_tier === 'finance_hidden' && !['A01', 'SKU-A', 'SKU-C'].includes(label)) {
      return Response.json({ success: true, data: null, code: 'PERMISSION_DENIED' });
    }
    const reply = chartFactReplies.shift();
    if (reply) return Response.json({ success: true, data: { ...reply, source: 'rules' } });
    const finding = `${label} · ${req.series_values[0]}`;
    return Response.json({ success: true, data: {
      finding, suggestion: 'Review the displayed rows.', source: 'rules',
    } });
  });
  vi.stubGlobal('fetch', fetchChartFacts);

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
    replyWithChartFact(finding);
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
  ])('不按 %s 万元标题换算未确认来源的金额', async (locale, amount) => {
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
      expect(insightText(w)).toContain('Alpha · 123.45');
      expect(insightText(w)).not.toContain(amount);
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

  it('直接展示服务端核实的万元口径与小数精度', async () => {
    replyChart = WAN_YUAN_PIE;
    replyWithChartFact('酱牛肉占17.2%（161.90 万元）');
    const w = await askShareAs('factory_super_admin');
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
    expect(insightText(w)).toContain('酱牛肉占17.2%（161.90 万元）');
    w.unmount();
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
    const wrapper = await askShareAs('warehouse_manager');
    expect(wrapper.find('.chart-insight-finding').exists()).toBe(false);
    expect(wrapper.find('.chart-insight-suggestion').exists()).toBe(false);
    wrapper.unmount();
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

it.each([2, 12, 13, 90])('renders a %i-point date chart and its table with the expected view', async count => {
  const labels = Array.from({ length: count }, (_, i) => new Date(Date.UTC(2026, 7, 8 + i)).toISOString().slice(0, 10));
  replyCharts = [bar(labels, 'Date')];
  replyBlocks = { schema: 1, conclusion: { text: 'Daily output', emphasis: [] }, items: [{
    type: 'table', timeSeries: true, initialView: 'table', tableCollapsed: count > 31, rowCount: count, previewRows: count > 20 ? 10 : count,
    columns: [{ kind: 'text', label: 'Date' }, { kind: 'number', label: 'Output' }],
    rows: labels.map((label, index) => [label, { value: 300 + index, display: String(300 + index) }]),
  }] };
  const wrapper = await askShareAs('factory_super_admin');
  try {
    const answer = wrapper.get('[data-testid="ai-answer-blocks"]');
    expect(answer.find('.chart-container').exists()).toBe(true);
    if (count <= 12) {
      expect(answer.findAll('tbody tr')).toHaveLength(count);
      expect(answer.find('.view-switch').exists()).toBe(false);
      expect(answer.get('.chart-container').element.compareDocumentPosition(answer.get('table').element) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    } else {
      expect(answer.find('table').exists()).toBe(false);
      expect(answer.get('.chart-container').classes()).toContain('dense-date-chart');
      const [option] = h.setOption.mock.lastCall!;
      const label = option.xAxis.axisLabel;
      expect(label.rotate).toBe(0);
      const visible = labels.filter((date, index) => label.interval(index, date));
      expect(visible.length).toBeGreaterThan(1);
      expect(visible.length).toBeLessThanOrEqual(8);
      expect(visible[0]).toBe(labels[0]);
      expect(visible.at(-1)).toBe(labels.at(-1));
      await answer.findAll('.view-switch button')[1]!.trigger('click');
      expect(answer.findAll('tbody tr')).toHaveLength(count > 20 ? 10 : count);
    }
  } finally {
    wrapper.unmount();
  }
});

it.each(Object.entries(uploadTimeSeries).flatMap(([locale, cases]) =>
  Object.entries(cases).map(([name, wire]) => ({ locale, name, wire }))))(
  'renders the backend upload payload for $locale $name', async ({ locale, name, wire }) => {
    setExplicitLocale(locale);
    replyCharts = wire.charts;
    replyBlocks = wire.blocks;
    replyAnswer = wire.answer;
    const wrapper = await askShareAs('factory_super_admin');
    try {
      const answer = wrapper.get('[data-testid="ai-answer-blocks"]');
      const rowCounts = { monthly: 4, daily: 0, product: 3, batch: 13 };
      expect(answer.findAll('tbody tr')).toHaveLength(rowCounts[name as keyof typeof rowCounts]);
      expect(answer.find('.chart-container').exists()).toBe(name === 'monthly' || name === 'daily');
      if (name === 'monthly') {
        expect(wire.charts[0]?.type).toBe('bar');
        const chart = answer.get('.chart-container').element;
        expect(chart.compareDocumentPosition(answer.get('table').element) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
        expect(answer.find('.view-switch').exists()).toBe(false);
      }
      if (name === 'daily') {
        const option = h.setOption.mock.lastCall?.[0];
        expect(option.series[0].data).toHaveLength(90);
        const { interval, rotate } = option.xAxis.axisLabel;
        expect(rotate).toBe(0);
        const shown = option.xAxis.data.filter((label: string, index: number) => interval(index, label));
        expect(shown.length).toBeGreaterThan(1);
        expect(shown.length).toBeLessThanOrEqual(8);
      }
    } finally {
      wrapper.unmount();
    }
  },
);

it.each([
  ['zh-CN', '日均（kg）'],
  ['en-US', 'Daily avg (kg)'],
  ['it-IT', 'Media giornaliera (kg)'],
] as const)('renders the monthly daily averages from an older %s cache', async (locale, heading) => {
  await setExplicitLocale(locale);
  const wire = structuredClone(uploadTimeSeries[locale].monthly);
  const table = wire.blocks.items[0]!;
  if (!('timeSeries' in table)) throw new Error('Expected a time-series fixture');
  delete (table as { timeSeries?: boolean }).timeSeries;
  replyCharts = wire.charts;
  replyBlocks = wire.blocks;
  replyAnswer = wire.answer;
  const wrapper = await askShareAs('factory_super_admin');
  try {
    const answer = wrapper.get('[data-testid="ai-answer-blocks"]');
    expect(answer.get('.chart-container').exists()).toBe(true);
    expect(answer.findAll('th').map(cell => cell.text())[1]).toBe(heading);
    expect(answer.findAll('tbody tr')).toHaveLength(4);
    expect(answer.find('.view-switch').exists()).toBe(false);
  } finally {
    wrapper.unmount();
  }
});

it('keeps the primary average annotation and other reference lines from a cached chart', async () => {
  const average = { name: 'Average', type: 'average' };
  const target = { name: 'Target', yAxis: 60 };
  replyCharts = [{ type: 'bar', title: 'Output', option: {
    title: { text: 'Output' },
    xAxis: { type: 'category', data: ['Alpha', 'Beta', 'Gamma'] },
    yAxis: { type: 'value' },
    series: [
      { type: 'bar', name: 'Output', data: [30, 42, 48], markLine: { data: [average] } },
      { type: 'line', name: 'Good units', data: [31, 42, 47], markLine: { data: [average, target] } },
    ],
  } }];
  const wrapper = await askShareAs('factory_super_admin');
  try {
    const [option] = h.setOption.mock.lastCall!;
    expect(option.series[0].markLine.data).toEqual([
      { ...average, label: expect.objectContaining({ position: 'insideEndTop' }) },
    ]);
    expect(option.series[1].markLine.data).toEqual([target]);
    expect(option.series.map((item: { data: number[] }) => item.data)).toEqual([[30, 42, 48], [31, 42, 47]]);
  } finally {
    wrapper.unmount();
  }
});

it.each(['cache-only', 'logged', 'missing-fields', 'failed', 'incomplete', 'deadline'] as const)('limits feedback to valid completed targets (%s)', async status => {
  replyCharts = [];
  replyCacheToken = 'cache-only';
  replySuccess = status !== 'failed';
  replyIncomplete = status === 'incomplete' || status === 'deadline';
  if (status !== 'cache-only') replyLogId = 725;
  if (status === 'deadline') replyIncompleteReason = 'deadline_exceeded';
  if (status === 'missing-fields') replyBlocks = {
    schema: 1, conclusion: { text: 'The input has no pressure field.', emphasis: [] },
    items: [{ type: 'details', kind: 'fields', title: 'Available fields', fields: ['日期'] }],
  };
  const wrapper = await askShareAs('factory_super_admin');
  try {
    const buttons = wrapper.findAll('[data-testid="aiq-feedback"] button');
    expect(buttons).toHaveLength(status === 'logged' ? 2 : status === 'cache-only' ? 1 : 0);
    expect(wrapper.find('.truncated-retry-bar').exists()).toBe(replyIncomplete);
    if (status === 'logged') {
      vi.mocked(logFeedback).mockResolvedValueOnce(false);
      await buttons[0]!.trigger('click');
      await flushPromises();
      expect(logFeedback).toHaveBeenCalledWith(725, 1, undefined);
      expect(buttons[0]!.attributes('aria-pressed')).toBe('false');
      await buttons[0]!.trigger('click');
      await flushPromises();
      expect(logFeedback).toHaveBeenCalledTimes(2);
      expect(buttons[0]!.attributes('aria-pressed')).toBe('true');
    }
  } finally {
    wrapper.unmount();
  }
});

it.each([
  ['deadline_exceeded', '生成答复超过 25 秒，已停止。'],
  ['provider_incomplete', '模型未能生成完整答复。'],
  ['language_mismatch', '生成的答复与界面语言不符。'],
  ['verification_failed', '未能核实完整答复。'],
  ['no_usable_plan', '未能建立可执行的查询方案。'],
  [undefined, '本次未能提供完整答复。'],
  ['future_reason', '本次未能提供完整答复。'],
] as const)('explains incomplete SSE answers and retries the same question (%s)', async (reason, notice) => {
  await setExplicitLocale('zh-CN');
  replyIncomplete = true;
  replyIncompleteReason = reason;
  replyCharts = [];
  const wrapper = await askShareAs('factory_super_admin');
  try {
    const bar = wrapper.get('.truncated-retry-bar');
    expect(bar.get('[role="status"]').text()).toBe(notice + '（没有执行任何写操作）');
    expect(bar.text().includes('25 秒')).toBe(reason === 'deadline_exceeded');
    expect(bar.get('button').text()).toBe('重新提问');
    const [firstRequest] = chatAnalysisStreamMock.mock.calls[0]!;
    const bubbles = wrapper.findAll('[data-testid="aiq-user-bubble"]').length;
    await bar.get('button').trigger('click');
    await flushPromises();
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(2);
    expect(chatAnalysisStreamMock.mock.calls[1]?.[0]).toEqual(firstRequest);
    expect(firstRequest).toHaveProperty('turnId', expect.any(String));
    expect(wrapper.findAll('[data-testid="aiq-user-bubble"]')).toHaveLength(bubbles);
    if (reason === 'language_mismatch') expect(wrapper.text()).not.toContain(replyAnswer);
  } finally {
    wrapper.unmount();
  }
});

it('keeps a failed question and answer out of the next turn context', async () => {
  replyIncomplete = true;
  replyIncompleteReason = 'provider_incomplete';
  replyCharts = [];
  replyAnswer = '第一次只有残片。';
  const wrapper = await askShareAs('factory_super_admin');
  try {
    const vm = wrapper.vm as unknown as Vm;
    vm.inputQuery = '请继续核对其它记录。';
    await vm.handleSendMessage();
    await flushPromises();
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(2);
    expect(chatAnalysisStreamMock.mock.calls[1]?.[0]).toMatchObject({ history: undefined });
  } finally {
    wrapper.unmount();
  }
});

it.each(['Batch ID', 'Product ID'])('keeps date-shaped %s rows categorical', async heading => {
  const labels = Array.from({ length: 13 }, (_, i) => `2026-01-${String(i + 1).padStart(2, '0')}`);
  replyCharts = [{ ...bar(labels, heading), type: 'line' }];
  replyBlocks = { schema: 1, conclusion: { text: 'Grouped output', emphasis: [] }, items: [{
    type: 'table', initialView: 'table', tableCollapsed: false, rowCount: 13, previewRows: 13,
    columns: [{ kind: 'text', label: heading }, { kind: 'number', label: 'Output' }],
    rows: labels.map(label => [label, { value: 1, display: '1' }]),
  }] };
  const wrapper = await askShareAs('factory_super_admin');
  try {
    const answer = wrapper.get('[data-testid="ai-answer-blocks"]');
    expect(answer.findAll('tbody tr')).toHaveLength(13);
    expect(answer.find('.chart-container').exists()).toBe(false);
    await answer.findAll('.view-switch button')[0]!.trigger('click');
    await flushPromises();
    expect(answer.find('.dense-date-chart').exists()).toBe(false);
    expect(h.setOption.mock.lastCall?.[0].xAxis.axisLabel.interval).toBe('auto');
  } finally {
    wrapper.unmount();
  }
});

it('keeps one Tier2 provider and request per completed answer block', async () => {
  setExplicitLocale('en-US');
  const labels = Array.from({ length: 13 }, (_, i) => `Channel ${i}`);
  const data = labels.map((_, i) => i === 0 ? 11 : 0);
  const chart = bar(labels, 'Channel');
  const options = { ...chart.option, title: { text: 'Total Revenue by Channel' }, yAxis: { type: 'value', name: 'CNY' },
    series: [{ name: 'Total Revenue', type: 'bar', data }] };
  replyCharts = [{ ...chart, option: options }];
  replyAnswer = 'Total Revenue by Channel';
  replyBlocks = { schema: 1, conclusion: { text: replyAnswer, emphasis: [] }, items: [{
    type: 'table', initialView: 'chart', tableCollapsed: false, rowCount: 13, previewRows: 13,
    columns: [{ kind: 'text', label: 'Channel' }, { kind: 'number', label: 'Revenue', unit: 'CNY' }],
    rows: labels.map((label, i) => [label, { value: data[i], display: String(data[i]) }]),
  }] };
  const fetchMock = vi.fn(async (_url: RequestInfo | URL) => Response.json({ success: true, data: { finding: 'Tier2 result', source: 'template' } }));
  vi.stubGlobal('fetch', fetchMock);
  let finish!: () => void;
  const gate = new Promise<void>(resolve => { finish = resolve; });
  beforeDone = () => gate;
  const wrapper = await askShareAs('factory_super_admin');
  try {
    expect(wrapper.findComponent(ChartInsightProvider).exists()).toBe(false);
    expect(fetchMock).not.toHaveBeenCalled();
    finish();
    await flushPromises();
    const answer = wrapper.get('[data-testid="ai-answer-blocks"]');
    await vi.waitFor(() => expect(answer.get('.chart-insight-finding').text()).toContain('Tier2 result'));
    const finding = answer.get('.chart-insight-finding').element;
    const [showChart, showTable] = answer.findAll('.view-switch button');
    await showTable!.trigger('click');
    const hiddenFinding = answer.find('.chart-insight-finding');
    expect(hiddenFinding.exists() && hiddenFinding.isVisible()).toBe(false);
    await showChart!.trigger('click');
    await flushPromises();
    await vi.waitFor(() => expect(answer.get('.chart-insight-finding').text()).toContain('Tier2 result'));
    replyBlocks = undefined;
    replyCharts = [];
    replyAnswer = 'Next answer';
    const vm = wrapper.vm as unknown as Vm;
    vm.inputQuery = 'Next question';
    await vm.handleSendMessage();
    await flushPromises();
    await wrapper.findAll('button').find(button => button.text() === 'New topic')!.trigger('click');
    await new Promise(resolve => setTimeout(resolve, 100));
    expect(fetchMock.mock.calls.filter(([url]) => String(url).endsWith('/chart-insight'))).toHaveLength(1);
    expect(answer.get('.chart-insight-finding').element === finding).toBe(true);
  } finally {
    finish();
    wrapper.unmount();
    vi.unstubAllGlobals();
  }
});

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
  vi.unstubAllGlobals();
});

it('保留服务端事实正文和建议', async () => {
  setExplicitLocale('zh-CN');
  const finding = '营收合计 · DEMO产品C占图内合计的 44.0%。';
  const suggestion = '可查看图表与明细核对这一项。';
  replyWithChartFact(finding, suggestion);
  const wrapper = await askShareAs('factory_super_admin');
  expect(insightText(wrapper)).toBe(finding);
  expect(wrapper.get('.chart-insight-suggestion').text()).toContain(suggestion);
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
  replyWithChartFact('SKU-C占44.0%（¥4,399）');
  const wrapper = await askShareAs('factory_super_admin');
  expect(insightText(wrapper)).toContain('SKU-C占44.0%（¥4,399）');

  for (const [locale, shares, amount, suggestion] of [
    ['en-US', ['44.0%', '28.4%', '27.6%'], 'CN¥4,399', 'Suggestion: SKU-C accounts for 44.0% of the total.'],
    ['it-IT', ['44,0%', '28,4%', '27,6%'], '4399 CN¥', 'Suggerimento: SKU-C rappresenta il 44,0% del totale.'],
  ] as const) {
    replyWithChartFact(`SKU-C: ${shares.join(', ')} (${amount})`, suggestion.split(': ')[1]);
    setExplicitLocale(locale);
    await flushPromises();
    expect(wrapper.find('.chart-insight-finding').exists()).toBe(false);
    await settleChartFacts();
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
  ['zh-CN', '产量', '良品数'],
  ['en-US', 'Production', 'Good units'],
  ['it-IT', 'Produzione', 'Unità conformi'],
] as const)('sends only the primary series when a stack name crosses axes in %s', async (locale, primary, secondary) => {
  setExplicitLocale(locale);
  replyCharts = [{
    type: 'bar', title: primary,
    option: {
      xAxis: { type: 'category', data: ['A01', 'B01', 'C01'] },
      yAxis: [{ type: 'value', name: 'kg' }, { type: 'value', name: 'pcs' }],
      series: [
        { type: 'bar', name: primary, stack: 'totals', yAxisIndex: 0, data: [130, 110, 164.16] },
        { type: 'bar', name: secondary, stack: 'totals', yAxisIndex: 1, data: [90, 30, 151.84] },
      ],
    },
  }];
  const wrapper = await askShareAs('factory_super_admin');
  try {
    const request = fetchChartFacts.mock.calls.find(([url]) => String(url).endsWith('/chart-insight'));
    expect(request).toBeDefined();
    expect(JSON.parse(String(request?.[1]?.body))).toMatchObject({
      series_labels: ['A01', 'B01', 'C01'], series_values: [130, 110, 164.16],
    });
    expect(insightText(wrapper)).not.toContain('316');
    if (locale !== 'zh-CN') expect(insightText(wrapper)).not.toMatch(/\p{Script=Han}/u);
  } finally {
    wrapper.unmount();
  }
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
    replyWithChartFact('DEMO产品C占44.0%（¥4,399）。');
    const w = await askShareAs('factory_super_admin');
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
    const text = insightText(w);
    expect(text).not.toContain('无成本查看权限');
    expect(text).toContain('DEMO产品C占44.0%');
    expect(text).toContain('¥');
  });

  it('阴性对照: 无价格查看权限的角色 (warehouse_manager) 无金额图洞察', async () => {
    expect(usePermissionStore().canViewPrice).toBe(false);
    const w = await askShareAs('warehouse_manager');
    expect(usePermissionStore().canViewPrice).toBe(false);
    expect(w.find('.chart-insight-finding').exists()).toBe(false);
    expect(w.find('.chart-insight-suggestion').exists()).toBe(false);
    w.unmount();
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
    await settleChartFacts();
    expect(h.setOption.mock.lastCall?.[0].series[0].data).toEqual([1, 2, 3]);
    expect(h.setOption.mock.lastCall?.[0].title.show).toBe(false);
    const insight = first.findComponent(ChartInsightProvider);
    expect(insight.exists()).toBe(true);
    expect(insight.props('perms')).toEqual({ canViewFinance: false });
    expect(insight.props('chart')?.config.series[0]?.data).toEqual([1, 2, 3]);
    const finding = first.get('.chart-insight-finding').element;
    await table!.trigger('click');
    expect(first.get('.chart-insight-finding').element === finding).toBe(true);
    expect(first.get('.chart-insight-finding').isVisible()).toBe(false);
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
    await settleChartFacts();
    expect(second!.get('.chart-insight-suggestion').text()).toContain('Suggerimento');
    await second!.findAll('.view-switch button')[1]!.trigger('click');
    expect(second!.get('.chart-insight-finding').isVisible()).toBe(false);
    expect(first!.findComponent(ChartInsightProvider).exists()).toBe(true);
    expect(second!.findAll('tbody tr').map(row => row.findAll('td')[1]?.text())).toEqual(['252', '251', '250']);
  } finally {
    wrapper.unmount();
  }
});
