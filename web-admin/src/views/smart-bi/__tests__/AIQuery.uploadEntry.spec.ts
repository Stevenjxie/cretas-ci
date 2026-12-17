/**
 * B355-S1B: 问数据 AIQuery.vue 统一入口。
 * 开关 (feature-config ai_upload_entry) 开 + 显式选表 => 走 Java 流入口 (contractVersion/uploadId/sourceScope);
 * 开关关 / 没读到 => 与改前逐字一致 (直连 chatAnalysisStream, 不碰 fetch)。
 * 真实组件收发: 只 mock fetch (SSE) 与开关读取, 其余是产品代码。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { setExplicitLocale } from '@/i18n/preferences';

const executeIntentMock = vi.fn();
const chatAnalysisStreamMock = vi.fn(() => ({ abort: vi.fn() }));
const chatAnalysisMock = vi.fn(async () => ({ success: false }));
const entryEnabledMock = vi.fn(async (_factoryId: string) => true);

vi.mock('@/api/smartbi/intent-chat', () => ({
  executeIntent: (...args: unknown[]) => executeIntentMock(...args),
  confirmIntentAction: vi.fn(),
  fetchCachedXlsx: vi.fn(),
  submitIntentFeedback: vi.fn(async () => true),
}));
vi.mock('@/api/smartbi', () => ({
  chatAnalysis: (...args: unknown[]) => chatAnalysisMock(...(args as [])),
  chatAnalysisStream: (...args: unknown[]) => chatAnalysisStreamMock(...(args as [])),
  getUploadHistory: vi.fn(async () => []),
  deduplicateUploads: vi.fn(async () => ({})),
  logFeedback: vi.fn(async () => ({})),
}));
vi.mock('@/api/smartbi/uploadEntry', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/smartbi/uploadEntry')>(),
  getUploadEntryEnabled: (factoryId: string) => entryEnabledMock(factoryId),
  uploadEntryBlockedForViewer: () => false,
}));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'F001', businessDomain: 'FACTORY', user: { id: 1 } }),
}));
vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: vi.fn() }),
}));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }) },
}));
vi.mock('@/utils/echarts-fmt', () => ({ processEChartsOptions: (o: unknown) => o }));
vi.mock('@/composables/useChartResize', () => ({
  useChartResize: () => ({ observe: vi.fn(), disconnect: vi.fn() }),
}));
vi.mock('marked', () => ({ marked: (s: string) => s }));
vi.mock('dompurify', () => ({ default: { sanitize: (s: string) => s } }));
vi.mock('@/components/smartbi', () => ({ AIInsightPanel: { template: '<div />' } }));
vi.mock('@/components/smartbi/SmartBIEmptyState.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/components/smart-bi/MaterializedAnalysisPanel.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/api/smartbi/materialized', () => ({ listFactoryTemplates: vi.fn(async () => []) }));
// B335 答复回读/回写走自己的 fetch; 本文件按 fetch 调用数断言 SSE 入口, 隔离掉。
vi.mock('@/api/smartbi/askHistory', () => ({
  readAskHistory: vi.fn(async () => ({ status: 'empty' })),
  saveAskHistoryMessage: vi.fn(async () => true),
}));

import AIQuery from '../AIQuery.vue';
import { usePermissionStore } from '@/store/modules/permission';

const globalStubs = {
  'el-button': {
    props: ['disabled', 'loading'],
    emits: ['click'],
    template: '<button class="el-button" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-link': { emits: ['click'], template: '<a class="el-link" @click="$emit(\'click\')"><slot /></a>' },
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': { template: '<input />' },
  'el-autocomplete': { template: '<div class="el-autocomplete"><slot :item="{ value: \'\' }" /></div>' },
  'el-tag': { template: '<span><slot /></span>' },
  'el-tooltip': { template: '<div><slot /></div>' },
  'el-table': { template: '<table><slot /></table>' },
  'el-table-column': { template: '<td><slot /></td>' },
  'el-select': { props: ['modelValue'], emits: ['update:modelValue'], template: '<select><slot /></select>' },
  'el-option': { template: '<option><slot /></option>' },
  'el-switch': { template: '<input type="checkbox" />' },
  'el-empty': { template: '<div><slot /></div>' },
  'el-alert': { template: '<div><slot /></div>' },
  'el-segmented': { props: ['modelValue', 'options'], emits: ['update:modelValue'], template: '<div class="el-segmented" />' },
};

interface Msg {
  role: string;
  content: string;
  loading?: boolean;
  incompleteReason?: string;
  clarifyActions?: string[];
}
interface Vm {
  inputQuery: string;
  selectedUploadId: number | null;
  handleSendMessage: () => Promise<void>;
  chatHistory: Msg[];
}

const ev = (name: string, data: unknown) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
const okResult = {
  status: 'COMPLETED', intentCode: 'UPLOAD_ANALYSIS', intentRecognized: true,
  resultData: { success: true, answer: '各产品销售额占比如下', charts: [] },
};

function stubSse(...streams: string[][]) {
  const queue = [...streams];
  const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => {
    const frames = queue.shift() ?? [];
    return new Response(new ReadableStream<Uint8Array>({
      start(controller) {
        for (const frame of frames) controller.enqueue(new TextEncoder().encode(frame));
        controller.close();
      },
    }));
  });
  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
}

async function mountAs(role = 'factory_super_admin'): Promise<VueWrapper> {
  usePermissionStore().setRole(role, 'F001', 'FACTORY', 1, { skipDbLoad: true });
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs } });
  await flushPromises();
  return wrapper;
}

async function ask(wrapper: VueWrapper, question: string) {
  const vm = wrapper.vm as unknown as Vm;
  vm.inputQuery = question;
  await vm.handleSendMessage();
  await flushPromises();
  await new Promise(resolve => setTimeout(resolve, 30));
  await flushPromises();
}

const lastAssistant = (wrapper: VueWrapper) =>
  [...(wrapper.vm as unknown as Vm).chatHistory].reverse().find(m => m.role === 'assistant')!;

describe('AIQuery 问数据统一入口 (B355-S1B)', () => {
  afterEach(() => { setExplicitLocale(); vi.unstubAllGlobals(); });
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
    executeIntentMock.mockReset();
    chatAnalysisStreamMock.mockReset();
    chatAnalysisStreamMock.mockImplementation(() => ({ abort: vi.fn() }));
    chatAnalysisMock.mockClear();
    entryEnabledMock.mockReset();
    entryEnabledMock.mockResolvedValue(true);
  });

  it.each([
    ['result', okResult],
    ['result', { status: 'NEED_CLARIFICATION', message: 'Which month?' }],
    ['error', { message: 'Please retry.' }],
  ] as const)('preserves a single degraded notice on %s %o', async (event, response) => {
    const degradedNotice = 'AI limitata. Riprova.';
    stubSse([
      ev(event, { ...response, degraded: true, degradedNotice, degradedReason: 'FALLBACK_TIMEOUT' }),
      ev('complete', { degraded: true, degradedNotice: 'Duplicate' }),
    ]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, 'Monthly sales');
    expect(wrapper.findAll('[data-testid="ai-degraded-notice"]').map(el => el.text())).toEqual([degradedNotice]);
    expect(wrapper.text()).not.toContain('FALLBACK_TIMEOUT');
    wrapper.unmount();
  });

  it('开关关: 直连 chatAnalysisStream, 请求参数与改前一致, 不发 fetch', async () => {
    entryEnabledMock.mockResolvedValue(false);
    const fetchMock = stubSse([]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, '各产品的销售额占比是多少？');
    expect(fetchMock).not.toHaveBeenCalled();
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    expect((chatAnalysisStreamMock.mock.calls[0] as unknown[])[0]).toEqual({
      query: '各产品的销售额占比是多少？',
      templateCode: undefined,
      data: undefined,
      fields: undefined,
      table_type: undefined,
      uploadId: '77',
      uploadExplicitlySelected: true,
      history: undefined,
      sessionId: expect.any(String),
      turnId: expect.any(String),
    });
    wrapper.unmount();
  });

  it('开关没读到 (读取失败按 false): 同样走旧路径', async () => {
    entryEnabledMock.mockRejectedValue(new Error('feature-config down'));
    const fetchMock = stubSse([]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, '各产品的销售额占比是多少？');
    expect(fetchMock).not.toHaveBeenCalled();
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    wrapper.unmount();
  });

  it('开关开 + 显式选表: 走 Java 流入口, 带 contractVersion/uploadId/sourceScope, 首块即显示, 一个终态', async () => {
    const fetchMock = stubSse([
      ev('progress', { stage: 'upload_analysis', message: '正在分析' }),
      ev('chunk', '各产品'),
      ev('result', okResult),
      ev('complete', { status: 'COMPLETED' }),
    ]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, '各产品的销售额占比是多少？');
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    expect(chatAnalysisMock).not.toHaveBeenCalled();
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect(fetchMock).toHaveBeenCalledOnce();
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('/api/mobile/F001/ai-intents/execute/stream');
    expect(JSON.parse(String(init.body))).toEqual({
      userInput: '各产品的销售额占比是多少？', mode: 'READ', contractVersion: 1, uploadId: 77,
      sourceScope: 'current_upload', sessionId: expect.any(String),
    });
    const assistants = (wrapper.vm as unknown as Vm).chatHistory.filter(m => m.role === 'assistant' && m.content !== undefined);
    const answer = assistants[assistants.length - 1];
    expect(answer.content).toContain('各产品销售额占比如下');
    expect(answer.loading).toBe(false);
    wrapper.unmount();
  });

  it('开关开但没选具体表: 仍走旧路径 (不发 fetch)', async () => {
    const fetchMock = stubSse([]);
    const wrapper = await mountAs();
    await ask(wrapper, '查一下今天的库存');
    expect(fetchMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it.each([
    ['上传分析失败', '表格分析中断了，没有得到完整结果，请重新提问。'],
    ['选项失效', '上一轮的选择已失效，请重新提问。'],
    ['无权/找不到表', '找不到这张表，或当前账号无权使用它。请重新选择表格。'],
  ])('%s: 服务端原话显示, 不静默改投直连上传问答', async (_name, message) => {
    stubSse([ev('chunk', '半截'), ev('result', { status: 'FAILED', intentRecognized: false, message }), ev('complete', {})]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, '各产品的销售额占比是多少？');
    expect(lastAssistant(wrapper).content).toContain(message);
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    expect(chatAnalysisMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('断开: 没有终态就断流 = 标记为中断, 不补投', async () => {
    stubSse([ev('chunk', '半截答案')]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, '各产品的销售额占比是多少？');
    expect(lastAssistant(wrapper).incompleteReason).toBe('connection_interrupted');
    expect(chatAnalysisMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it.each([false, true])('renders checked text and cumulative charts before completion (interrupted=%s)', async interrupted => {
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    vi.stubGlobal('fetch', vi.fn(async () => new Response(new ReadableStream<Uint8Array>({
      start(controller) { stream = controller; },
    }))));
    const frame = async (name: string, data: unknown) => {
      stream.enqueue(new TextEncoder().encode(ev(name, data)));
      await flushPromises();
    };
    const chart = (title: string) => ({
      type: 'bar', title, option: { xAxis: { data: ['A', 'B'] }, series: [{ data: [10, 20] }] },
    });
    const first = chart('First');
    const second = chart('Second');
    const wrapper = await mountAs();
    const vm = wrapper.vm as unknown as Vm;
    vm.selectedUploadId = 77;
    try {
      await ask(wrapper, 'Show production by product');
      await frame('chunk', 'Verified initial answer');
      expect(wrapper.text()).toContain('Verified initial answer');
      expect(wrapper.findAll('.chart-container')).toHaveLength(0);
      await frame('charts', [first]);
      expect(wrapper.findAll('.chart-container')).toHaveLength(1);
      if (interrupted) {
        stream.close();
        await flushPromises();
        expect(lastAssistant(wrapper).incompleteReason).toBe('connection_interrupted');
        expect(wrapper.text()).toContain('Verified initial answer');
        expect(wrapper.findAll('.chart-container')).toHaveLength(1);
      } else {
        await frame('charts', [first, second]);
        await frame('charts', [first, second]);
        expect(wrapper.findAll('.chart-container')).toHaveLength(2);
        await frame('result', { ...okResult, resultData: {
          ...okResult.resultData, answer: 'Verified corrected answer', charts: [first, second],
        } });
        await frame('complete', { status: 'COMPLETED' });
        stream.close();
        expect(wrapper.text()).toContain('Verified corrected answer');
        expect(wrapper.text()).not.toContain('Verified initial answer');
        expect(wrapper.findAll('.chart-container')).toHaveLength(2);
      }
    } finally {
      wrapper.unmount();
    }
  });

  it.each([
    [{ log_id: 42 }, 2],
    [{ cacheToken: 'fixture-cache-token' }, 1],
  ])('shows only the feedback choices supported by the completed answer', async (feedback, expected) => {
    stubSse([ev('result', { ...okResult, resultData: { ...okResult.resultData, ...feedback } })]);
    const wrapper = await mountAs();
    try {
      (wrapper.vm as unknown as Vm).selectedUploadId = 77;
      await ask(wrapper, 'Show production by product');
      expect(wrapper.get('[data-testid="aiq-feedback"]').findAll('button')).toHaveLength(expected);
    } finally {
      wrapper.unmount();
    }
  });

  const bodyOf = (fetchMock: ReturnType<typeof stubSse>, n: number) =>
    JSON.parse(String((fetchMock.mock.calls[n] as unknown as [string, RequestInit])[1].body));
  const settle = async () => {
    await flushPromises();
    await new Promise(resolve => setTimeout(resolve, 30));
    await flushPromises();
  };
  const QUESTION = '上个月黄油卖了多少';
  const clarify = (sessionId = 'choice-1') => ({
    status: 'NEED_CLARIFICATION', intentRecognized: true, message: '请选择要分析的数据', sessionId,
    suggestedActions: [
      { actionCode: 'SELECT_INTENT', actionName: '分析已选的表', parameters: { intentCode: 'UPLOAD_ANALYSIS:77' } },
      { actionCode: 'SELECT_INTENT', actionName: '销售排行', parameters: { intentCode: 'SALES_RANK', rankBy: 'qty' } },
    ],
  });
  const entryOff = { status: 'FAILED', intentRecognized: false, intentCode: 'UPLOAD_ENTRY_OFF', message: 'x' };

  it('M1 真点「分析已选的表」: 用服务端选项会话 id, 与聊天会话不同; 之后回到聊天会话', async () => {
    const fetchMock = stubSse(
      [ev('result', clarify()), ev('complete', {})],
      [ev('result', okResult), ev('complete', {})],
      [ev('result', okResult), ev('complete', {})],
    );
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    expect(lastAssistant(wrapper).clarifyActions).toEqual(['分析已选的表', '销售排行']);

    await wrapper.find('[data-testid="suggested-action-0"]').trigger('click');
    await settle();
    const first = bodyOf(fetchMock, 0);
    const second = bodyOf(fetchMock, 1);
    expect(second.sessionId).toBe('choice-1');
    expect(second.sessionId).not.toBe(first.sessionId);
    expect(second).toMatchObject({ intentCode: 'UPLOAD_ANALYSIS:77', uploadId: 77, contractVersion: 1, userInput: QUESTION });
    expect(lastAssistant(wrapper).content).toContain('各产品销售额占比如下');

    await ask(wrapper, '再问一个');
    expect(bodyOf(fetchMock, 2).sessionId).toBe(first.sessionId);
    wrapper.unmount();
  });

  it('M1 等待选择 / 缺参期间的文字回复用选项会话, 用完回到聊天会话', async () => {
    const fetchMock = stubSse(
      [ev('result', { status: 'NEED_MORE_INFO', intentRecognized: true, message: '哪一道工序？', sessionId: 'task-1' }), ev('complete', {})],
      [ev('result', okResult), ev('complete', {})],
      [ev('result', okResult), ev('complete', {})],
    );
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    await ask(wrapper, '切块');
    await ask(wrapper, '下一题');
    const chat = bodyOf(fetchMock, 0).sessionId;
    expect(bodyOf(fetchMock, 1).sessionId).toBe('task-1');
    expect(bodyOf(fetchMock, 2).sessionId).toBe(chat);
    wrapper.unmount();
  });

  it('M2 点系统选项: 气泡显示按钮名, userInput 发原话, 带 intentCode + 同 RN 的澄清上下文', async () => {
    const fetchMock = stubSse(
      [ev('result', clarify()), ev('complete', {})],
      [ev('result', { status: 'COMPLETED', intentRecognized: true, intentCode: 'SALES_RANK', message: '黄油上月销量 12' }), ev('complete', {})],
    );
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    await wrapper.find('[data-testid="suggested-action-1"]').trigger('click');
    await settle();
    const second = bodyOf(fetchMock, 1);
    expect(second).toMatchObject({
      userInput: QUESTION, intentCode: 'SALES_RANK', sessionId: 'choice-1',
      context: { rankBy: 'qty', clarificationSelection: true, clarificationCandidates: ['UPLOAD_ANALYSIS:77', 'SALES_RANK'] },
    });
    const users = (wrapper.vm as unknown as Vm).chatHistory.filter(m => m.role === 'user');
    expect(users[users.length - 1].content).toBe('销售排行');
    expect(lastAssistant(wrapper).content).toContain('黄油上月销量 12');
    expect(lastAssistant(wrapper).content).toContain('这是系统数据，不是所选表');
    wrapper.unmount();
  });

  it('M3 切表后点旧按钮: 不发请求、不改投, 显示选项已失效', async () => {
    const fetchMock = stubSse([ev('result', clarify()), ev('complete', {})]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    (wrapper.vm as unknown as Vm).selectedUploadId = 88;
    await wrapper.find('[data-testid="suggested-action-0"]').trigger('click');
    await settle();
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect(lastAssistant(wrapper).content).toBe('上一轮的选择已失效，请重新提问。');
    wrapper.unmount();
  });

  it('M4 服务端回「入口设置已变化」: 显示三语文案并重读开关, 不走旧路径', async () => {
    const fetchMock = stubSse(
      [ev('result', clarify()), ev('complete', {})],
      [ev('result', entryOff), ev('complete', {})],
    );
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    const reads = entryEnabledMock.mock.calls.length;
    entryEnabledMock.mockResolvedValue(false);
    await ask(wrapper, '再问');
    await settle();
    expect(lastAssistant(wrapper).content).toBe('问数据入口设置已变化，请刷新页面后重新提问。');
    expect(entryEnabledMock.mock.calls.length).toBeGreaterThan(reads);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('M4 重读为关之后再问: 走旧直连路径 (与改前一致)', async () => {
    stubSse([ev('result', entryOff), ev('complete', {})]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    entryEnabledMock.mockResolvedValue(false);
    await ask(wrapper, QUESTION);
    await settle();
    await ask(wrapper, '下一问');
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    wrapper.unmount();
  });

  it('M5 重试旧气泡: 新会话 id (不省略, 不等于当前聊天会话), 不带 intentCode', async () => {
    const fetchMock = stubSse(
      [ev('chunk', '半截')],
      [ev('result', okResult), ev('complete', {})],
      [ev('result', okResult), ev('complete', {})],
    );
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    await ask(wrapper, '第二问');
    const chat = bodyOf(fetchMock, 0).sessionId;
    await wrapper.find('.truncated-retry-bar button').trigger('click');
    await settle();
    const retry = bodyOf(fetchMock, 2);
    expect(retry.sessionId).toEqual(expect.any(String));
    expect(retry.sessionId).not.toBe(chat);
    expect(retry.intentCode).toBeUndefined();
    expect(retry).toMatchObject({ userInput: QUESTION, contractVersion: 1, uploadId: 77 });
    const turnId = (call: number) => new Headers(fetchMock.mock.calls[call]?.[1]?.headers).get('X-AI-Client-Turn-Id');
    expect(turnId(0)).toMatch(/^[0-9a-f-]{36}$/);
    expect(turnId(1)).not.toBe(turnId(0));
    expect(turnId(2)).toBe(turnId(0));
    wrapper.unmount();
  });

  it('后补 3: 操作页选了表的问题不走统一入口 (维持旧路径)', async () => {
    const fetchMock = stubSse([]);
    const wrapper = await mountAs();
    const vm = wrapper.vm as unknown as Vm & { activeAiTab: string };
    vm.selectedUploadId = 77;
    vm.activeAiTab = 'operate';
    await ask(wrapper, QUESTION);
    expect(fetchMock).not.toHaveBeenCalled();
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    wrapper.unmount();
  });

  // ── B473: 等待选择 / 补参只有一个 pendingTurn, 按钮与打字只经一个消费函数 ──
  const EXPIRED = '上一轮的选择已失效，请重新提问。';
  it.each(['新话题', '清空对话'])('B473 %s 后再选同表，下一句不消费旧澄清', async label => {
    const fetchMock = stubSse(
      [ev('result', clarify()), ev('complete', {})],
      [ev('result', okResult), ev('complete', {})],
    );
    const wrapper = await mountAs();
    try {
      const vm = wrapper.vm as unknown as Vm;
      vm.selectedUploadId = 77;
      await ask(wrapper, QUESTION);
      const action = '[data-testid="suggested-action-0"]';
      expect(wrapper.find(action).exists()).toBe(true);
      await wrapper.findAll('button').find(b => b.text() === label)!.trigger('click');
      expect(wrapper.text().includes(QUESTION)).toBe(label === '新话题');
      expect.soft(wrapper.find(action).exists()).toBe(false);
      vm.selectedUploadId = 77;
      await ask(wrapper, '本月销售额');
      expect(fetchMock).toHaveBeenCalledTimes(2);
      const next = bodyOf(fetchMock, 1);
      expect(next).toMatchObject({ userInput: '本月销售额', uploadId: 77, sessionId: expect.any(String) });
      expect(next.sessionId).not.toBe('choice-1');
      expect(next.sessionId).not.toBe(bodyOf(fetchMock, 0).sessionId);
    } finally {
      wrapper.unmount();
    }
  });

  it('新话题恢复工厂全部数据，清空对话保留手选表', async () => {
    const wrapper = await mountAs();
    try {
      const vm = wrapper.vm as unknown as Vm & { dataSources: { id: number; fileName: string }[] };
      vm.dataSources = [{ id: 77, fileName: 'sales.xlsx' }];
      await flushPromises();
      const picker = wrapper.getComponent('.data-source-select');
      picker.vm.$emit('update:modelValue', 77);
      const click = (label: string) => wrapper.findAll('button').find(b => b.text() === label)!.trigger('click');
      await click('清空对话');
      expect(picker.props('modelValue')).toBe(77);
      await click('新话题');
      expect(picker.props('modelValue')).toBe(0);
      expect(vm.selectedUploadId).toBe(0);
    } finally {
      wrapper.unmount();
    }
  });
  type TabVm = Vm & { activeAiTab: string };
  const usersOf = (wrapper: VueWrapper) => (wrapper.vm as unknown as Vm).chatHistory.filter(m => m.role === 'user');
  const expectExpiredNoResend = (wrapper: VueWrapper, fetchMock: ReturnType<typeof stubSse>, reply: string) => {
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    expect(chatAnalysisMock).not.toHaveBeenCalled();
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect(lastAssistant(wrapper).content).toBe(EXPIRED);
    expect(usersOf(wrapper).at(-1)!.content).toBe(reply);
  };

  it.each(['source', 'tab'])('B473 expires a pending choice after a round trip through another %s', async via => {
    const fetchMock = stubSse([ev('result', clarify()), ev('complete', {})]);
    const wrapper = await mountAs();
    const vm = wrapper.vm as unknown as TabVm;
    try {
      vm.selectedUploadId = 77;
      await ask(wrapper, QUESTION);
      if (via === 'source') {
        vm.selectedUploadId = 88;
        await flushPromises();
        vm.selectedUploadId = 77;
        await ask(wrapper, '1');
        expectExpiredNoResend(wrapper, fetchMock, '1');
      } else {
        vm.activeAiTab = 'operate';
        await flushPromises();
        vm.activeAiTab = 'consult';
        await wrapper.find('[data-testid="suggested-action-1"]').trigger('click');
        await settle();
        expectExpiredNoResend(wrapper, fetchMock, '销售排行');
      }
    } finally {
      wrapper.unmount();
    }
  });

  it('B473 P1 切表后打字「1」: 不发请求、不改投, 明确告知上一轮选择已失效; 之后新问题回到聊天会话并带新表', async () => {
    const fetchMock = stubSse(
      [ev('result', clarify()), ev('complete', {})],
      [ev('result', okResult), ev('complete', {})],
    );
    const wrapper = await mountAs();
    const vm = wrapper.vm as unknown as Vm;
    vm.selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    vm.selectedUploadId = 88;
    await ask(wrapper, '1');
    expectExpiredNoResend(wrapper, fetchMock, '1');
    expect(lastAssistant(wrapper).clarifyActions).toBeUndefined();
    // 旧气泡的按钮已收起
    expect(vm.chatHistory.some(m => m.clarifyActions?.length)).toBe(false);

    await ask(wrapper, '新表的销售额');
    expect(fetchMock).toHaveBeenCalledTimes(2);
    const chat = bodyOf(fetchMock, 0).sessionId;
    expect(bodyOf(fetchMock, 1)).toMatchObject({ sessionId: chat, uploadId: 88, userInput: '新表的销售额' });
    wrapper.unmount();
  });

  it('B473 缺参追问后切表: 下一句不被当成上一轮的参数, 失效并告知', async () => {
    const fetchMock = stubSse(
      [ev('result', { status: 'NEED_MORE_INFO', intentRecognized: true, message: '哪一道工序？', sessionId: 'task-1' }), ev('complete', {})],
    );
    const wrapper = await mountAs();
    const vm = wrapper.vm as unknown as Vm;
    vm.selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    vm.selectedUploadId = 88;
    await ask(wrapper, '切块');
    expectExpiredNoResend(wrapper, fetchMock, '切块');
    wrapper.unmount();
  });

  it.each([
    ['点系统选项按钮', 'button'],
    ['打字「1」', 'text'],
  ])('B473 P2 咨询页先问后切到操作页再%s: 不由所选表作答、不走直连上传问答, 失效并告知', async (_name, via) => {
    const fetchMock = stubSse([ev('result', clarify()), ev('complete', {})]);
    const wrapper = await mountAs();
    const vm = wrapper.vm as unknown as TabVm;
    vm.selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    vm.activeAiTab = 'operate';
    await flushPromises();
    if (via === 'button') {
      await wrapper.find('[data-testid="suggested-action-1"]').trigger('click');
      await settle();
      expectExpiredNoResend(wrapper, fetchMock, '销售排行');
    } else {
      await ask(wrapper, '1');
      expectExpiredNoResend(wrapper, fetchMock, '1');
    }
    wrapper.unmount();
  });

  it.each([
    ['button'],
    ['text'],
  ])('B473 按钮与打字同一消费: %s 在有效时都发到选项会话 + 原表; 切表后都同一句失效且 0 请求', async (via) => {
    const send = async (wrapper: VueWrapper) => {
      if (via === 'button') {
        await wrapper.find('[data-testid="suggested-action-0"]').trigger('click');
        await settle();
      } else {
        await ask(wrapper, '1');
      }
    };
    // 有效
    const okFetch = stubSse([ev('result', clarify()), ev('complete', {})], [ev('result', okResult), ev('complete', {})]);
    const okWrapper = await mountAs();
    (okWrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(okWrapper, QUESTION);
    await send(okWrapper);
    expect(okFetch).toHaveBeenCalledTimes(2);
    expect(bodyOf(okFetch, 1)).toMatchObject({ sessionId: 'choice-1', uploadId: 77, contractVersion: 1 });
    expect(lastAssistant(okWrapper).content).toContain('各产品销售额占比如下');
    okWrapper.unmount();
    vi.unstubAllGlobals();
    // 切表后
    const staleFetch = stubSse([ev('result', clarify()), ev('complete', {})]);
    const staleWrapper = await mountAs();
    const vm = staleWrapper.vm as unknown as Vm;
    vm.selectedUploadId = 77;
    await ask(staleWrapper, QUESTION);
    vm.selectedUploadId = 88;
    await flushPromises();
    await send(staleWrapper);
    expectExpiredNoResend(staleWrapper, staleFetch, via === 'button' ? '分析已选的表' : '1');
    staleWrapper.unmount();
  });

  it('B473 C⑤ 选着表而通用知识 / 闲聊作答 (无意图码): 不加「这是系统数据」; 有系统意图码才加', async () => {
    stubSse(
      [ev('result', { status: 'COMPLETED', intentRecognized: false, message: '毛利率是毛利除以收入' }), ev('complete', {})],
      [ev('result', { status: 'COMPLETED', intentRecognized: true, intentCode: 'SALES_RANK', message: '黄油上月销量 12' }), ev('complete', {})],
    );
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, '毛利率是什么意思');
    expect(lastAssistant(wrapper).content).toBe('毛利率是毛利除以收入');
    await ask(wrapper, '上个月黄油卖了多少');
    expect(lastAssistant(wrapper).content).toContain('这是系统数据，不是所选表');
    wrapper.unmount();
  });

  it.each([
    ['UPLOAD_CHOICE_EXPIRED', 'The previous choice is no longer valid. Please ask again.'],
    ['UPLOAD_SOURCE_DENIED', "This table can't be found, or your account can't use it. Please choose a table again."],
    ['UPLOAD_STREAM_FAILED', 'The table analysis was interrupted and no complete result was produced. Please ask again.'],
  ])('B473 英文界面: 服务端原因码 %s 显示英文词条, 不露中文原话', async (reasonCode, english) => {
    setExplicitLocale('en-US');
    stubSse([ev('result', { status: 'FAILED', intentRecognized: false, message: '中文原话', metadata: { reasonCode } }), ev('complete', {})]);
    const wrapper = await mountAs();
    (wrapper.vm as unknown as Vm).selectedUploadId = 77;
    await ask(wrapper, QUESTION);
    expect(lastAssistant(wrapper).content).toContain(english);
    expect(lastAssistant(wrapper).content).not.toContain('中文原话');
    wrapper.unmount();
  });
});
