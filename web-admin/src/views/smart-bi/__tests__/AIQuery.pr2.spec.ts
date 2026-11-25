/**
 * PR2 (问题 51/52): 咨询页选数据源跳过 Java / 澄清按钮 / 文案清洗 / 页头数字专员。
 * 挂载与 mock 同 AIQuery.stdLayout.spec.ts; 每个「没发生」配一个「另一条件下发生」的对照。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { setExplicitLocale } from '@/i18n/preferences';
import type { chatAnalysisStream } from '@/api/smartbi';

const h = vi.hoisted(() => ({
  routeMock: { query: {} as Record<string, string> },
  authState: { factoryId: 'F001', businessDomain: 'FACTORY', user: { id: 1 } } as Record<string, unknown>,
  clipboardWrite: undefined as unknown as ReturnType<typeof import('vitest').vi.fn>,
  messageSuccess: undefined as unknown as ReturnType<typeof import('vitest').vi.fn>,
  messageError: undefined as unknown as ReturnType<typeof import('vitest').vi.fn>,
}));

const executeIntentMock = vi.fn();
const chatAnalysisStreamMock = vi.fn((..._args: Parameters<typeof chatAnalysisStream>) => ({ abort: vi.fn() }));
const chatAnalysisMock = vi.fn<() => Promise<{ success: boolean; answer?: string }>>();
const fetchCachedXlsxMock = vi.fn<() => Promise<Blob>>();
const setChartOption = vi.fn();
const listFactoryTemplatesMock = vi.fn(async () => ({ success: true, templates: [] as unknown[] }));

vi.mock('@/api/smartbi/intent-chat', () => ({
  executeIntent: (...a: unknown[]) => executeIntentMock(...a),
  confirmIntentAction: vi.fn(),
  getPurchaseTaskGrantStatus: vi.fn(),
  fetchCachedXlsx: () => fetchCachedXlsxMock(),
  submitIntentFeedback: vi.fn(async () => true),
}));
vi.mock('@/api/smartbi', () => ({
  chatAnalysis: (...a: unknown[]) => chatAnalysisMock(...a),
  chatAnalysisStream: (...args: Parameters<typeof chatAnalysisStream>) => chatAnalysisStreamMock(...args),
  getUploadHistory: vi.fn(async () => []),
  deduplicateUploads: vi.fn(async () => ({})),
  logFeedback: vi.fn(async () => ({})),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => h.authState }));
vi.mock('vue-router', () => ({
  useRoute: () => h.routeMock,
  useRouter: () => ({ push: vi.fn() }),
}));
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>();
  const success = vi.fn();
  const error = vi.fn();
  h.messageSuccess = success;
  h.messageError = error;
  return { ...actual, ElMessage: Object.assign(vi.fn(), actual.ElMessage, { success, error }) };
});
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: setChartOption, resize: vi.fn(), dispose: vi.fn() }) },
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
vi.mock('@/api/smartbi/materialized', () => ({
  listFactoryTemplates: (...a: unknown[]) => listFactoryTemplatesMock(...(a as [])),
}));

import AIQuery from '../AIQuery.vue';

const globalStubs = {
  'el-button': {
    props: ['disabled', 'loading', 'size'],
    emits: ['click'],
    template: '<button class="el-button" :data-size="size" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-link': { emits: ['click'], template: '<a class="el-link" @click="$emit(\'click\')"><slot /></a>' },
  'el-icon': { template: '<i class="el-icon"><slot /></i>' },
  'el-input': { template: '<input />' },
  'el-autocomplete': {
    props: ['size'],
    template: '<div class="el-autocomplete" :data-size="size"><slot :item="{ value: \'x\' }" /></div>',
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>' },
  'el-tooltip': { template: '<div><slot /></div>' },
  'el-table': { template: '<table class="el-table"><slot /></table>' },
  'el-table-column': {
    props: ['label', 'prop', 'minWidth'],
    template: '<th class="col" :data-prop="prop" :data-min-width="minWidth">{{ label }}</th>',
  },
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

async function mountPage(domain: 'FACTORY' | 'RESTAURANT' = 'FACTORY', query: Record<string, string> = {}) {
  h.authState.businessDomain = domain;
  h.authState.factoryId = domain === 'RESTAURANT' ? 'RES_3101_009' : 'F001';
  h.routeMock.query = query;
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  await flushPromises();
  return wrapper;
}

async function send(wrapper: VueWrapper, question: string) {
  const vm = wrapper.vm as unknown as Vm;
  vm.inputQuery = question;
  await vm.handleSendMessage();
  await flushPromises();
}


const AIQUERY_SRC = readFileSync(resolve(__dirname, '../AIQuery.vue'), 'utf8');

beforeEach(() => {
  setActivePinia(createPinia());
  sessionStorage.clear();
  executeIntentMock.mockReset();
  chatAnalysisStreamMock.mockReset();
  chatAnalysisStreamMock.mockImplementation(() => ({ abort: vi.fn() }));
  chatAnalysisMock.mockReset();
  fetchCachedXlsxMock.mockReset();
  chatAnalysisMock.mockImplementation(async () => ({ success: false }));
  listFactoryTemplatesMock.mockReset();
  listFactoryTemplatesMock.mockImplementation(async () => ({ success: true, templates: [] }));
});
afterEach(() => {
  setExplicitLocale();
  document.body.innerHTML = '';
});

const answerBody = '[data-testid="aiq-assistant-body"]';

function expectCopy(actual: string, expected: string, locale: string) {
  expect(actual).toContain(expected);
  if (locale !== 'zh-CN') expect(actual).not.toMatch(/\p{Script=Han}/u);
}

describe.each([
  {
    locale: 'zh-CN', handled: '已为您处理。', details: '请补充信息后继续。',
    failed: '已理解您的问题，但暂时无法完成分析。',
    unmatched: '没有理解您的问题，请补充具体的门店、菜品、指标和时间范围。',
    chart: '关于上一张图：Chart detail', done: '分析完成', reconnect: '网络连接不稳定，正在尝试重新连接...',
    errors: ['抱歉，查询过程中发生错误，请稍后重试。', '请先选择一个数据源（上传 Excel 或选择已有数据），再进行 AI 问答',
      '分析服务暂时不可用，请稍后重试', 'AI 分析服务暂时不可用，请稍后重试。', '请求失败，请检查网络连接'],
    download: ['下载 Excel', '下载完成', '下载失败: Offline'],
  },
  {
    locale: 'it-IT', handled: 'Richiesta elaborata.', details: 'Aggiungi altre informazioni per continuare.',
    failed: 'Ho capito la domanda, ma al momento non riesco a completare l’analisi.',
    unmatched: 'Non ho capito la domanda. Specifica il negozio, il piatto, l’indicatore e il periodo.',
    chart: 'Sul grafico precedente: Chart detail', done: 'Analisi completata', reconnect: 'Connessione instabile. Tentativo di riconnessione...',
    errors: ['Si è verificato un errore durante la ricerca. Riprova più tardi.',
      'Prima di interrogare l’AI, carica un file Excel o seleziona una fonte dati esistente.',
      'Il servizio di analisi è temporaneamente indisponibile. Riprova più tardi.',
      'Il servizio di analisi AI è temporaneamente indisponibile. Riprova più tardi.',
      'Richiesta non riuscita. Controlla la connessione di rete.'],
    download: ['Scarica Excel', 'Download completato', 'Download non riuscito: Offline'],
  },
] as const)('factory chat in $locale', copy => {
  beforeEach(() => setExplicitLocale(copy.locale));

  it.each([
    ['SUCCESS', true, copy.handled],
    ['NEED_MORE_INFO', true, copy.details],
    ['FAILED', true, copy.failed],
    ['FUTURE_STATUS', true, copy.failed],
    ['NO_MATCH', false, copy.unmatched],
  ])('renders the fallback for %s', async (status, intentRecognized, expected) => {
    executeIntentMock.mockResolvedValueOnce({ status, intentRecognized });
    const wrapper = await mountPage();
    await send(wrapper, 'Show stock');
    expectCopy(wrapper.findAll(answerBody).at(-1)!.text(), expected, copy.locale);
  });

  it('renders the chart explanation without changing the supplied detail', async () => {
    executeIntentMock.mockResolvedValueOnce({
      status: 'SUCCESS', intentRecognized: true, message: 'Chart result',
      resultData: { chartGuide: 'Chart detail' },
    });
    const wrapper = await mountPage();
    await send(wrapper, 'Show stock');
    await send(wrapper, '这张图说明什么');
    expectCopy(wrapper.findAll(answerBody).at(-1)!.text(), copy.chart, copy.locale);
    expect(executeIntentMock).toHaveBeenCalledOnce();
  });

  it.each(['unknown error '.repeat(9), '422', '500', 'timeout', 'network'])(
    'renders the streaming error fallback for %.20s', async error => {
      const wrapper = await mountPage();
      (wrapper.vm as unknown as Vm).selectedUploadId = 1;
      await send(wrapper, 'Show stock');
      const expected = error.length > 100 ? copy.errors[0]
        : copy.errors[['422', '500', 'timeout', 'network'].indexOf(error) + 1];
      await chatAnalysisStreamMock.mock.lastCall?.[1].onError?.(error);
      await flushPromises();
      expectCopy(wrapper.findAll(answerBody).at(-1)!.text(), expected, copy.locale);
      expect(chatAnalysisMock).toHaveBeenCalledOnce();
    },
  );

  it.each([true, false])('renders completion with no answer (stream=%s)', async stream => {
    const wrapper = await mountPage();
    (wrapper.vm as unknown as Vm).selectedUploadId = 1;
    await send(wrapper, 'Show stock');
    const callbacks = chatAnalysisStreamMock.mock.lastCall![1];
    if (stream) {
      await callbacks.onDone?.({ success: true, answer: '' });
    } else {
      chatAnalysisMock.mockResolvedValueOnce({ success: true });
      await callbacks.onError?.('500');
    }
    await flushPromises();
    expectCopy(wrapper.findAll(answerBody).at(-1)!.text(), copy.done, copy.locale);
  });

  it('renders the watchdog reconnect message', async () => {
    const wrapper = await mountPage();
    (wrapper.vm as unknown as Vm).selectedUploadId = 1;
    vi.useFakeTimers();
    try {
      (wrapper.vm as unknown as Vm).inputQuery = 'Show stock';
      await (wrapper.vm as unknown as Vm).handleSendMessage();
      expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
      chatAnalysisStreamMock.mock.lastCall![1].onStatus?.('Working');
      await vi.advanceTimersByTimeAsync(30_000);
      expectCopy(wrapper.findAll(answerBody).at(-1)!.text(), copy.reconnect, copy.locale);
    } finally {
      wrapper.unmount();
      vi.useRealTimers();
    }
  });

  it.each([true, false])('localizes the download result (success=%s)', async success => {
    executeIntentMock.mockResolvedValueOnce({
      status: 'SUCCESS', intentRecognized: true, message: 'Report ready',
      resultData: { data: { download_url: '/download/report-cache' } },
    });
    const wrapper = await mountPage();
    await send(wrapper, 'Show stock');
    const button = wrapper.findAll('button').find(candidate => candidate.text() === copy.download[0]);
    expect(button).toBeDefined();
    const toast = success ? h.messageSuccess : h.messageError;
    toast.mockClear();
    const url = class extends URL {
      static createObjectURL = vi.fn(() => 'blob:http://localhost/report');
      static revokeObjectURL = vi.fn();
    };
    vi.stubGlobal('URL', url);
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    vi.useFakeTimers();
    try {
      if (success) fetchCachedXlsxMock.mockResolvedValueOnce(new Blob());
      else fetchCachedXlsxMock.mockRejectedValueOnce(new Error('Offline'));
      await button!.trigger('click');
      await vi.advanceTimersByTimeAsync(1000);
      expect(fetchCachedXlsxMock).toHaveBeenCalledOnce();
      expectCopy(toast.mock.lastCall?.[0] ?? '', copy.download[success ? 1 : 2], copy.locale);
    } finally {
      vi.useRealTimers();
      vi.unstubAllGlobals();
      click.mockRestore();
    }
  });
});

it('uses the new language for new messages and preserves existing and server-supplied text', async () => {
  const wrapper = await mountPage();
  const newTopic = wrapper.findAll('.header-right button').find(button => button.text() === '新话题');
  expect(newTopic).toBeDefined();
  await newTopic!.trigger('click');
  const old = wrapper.findAll(answerBody).at(-1)!.text();
  expect(old).toContain('已开新话题，下一句提问不再引用前文上下文（前文记录保留可见）');
  setExplicitLocale('it-IT');
  await wrapper.vm.$nextTick();
  const italianTopic = wrapper.findAll('.header-right button').find(button => button.text() === 'Nuovo tema');
  expect(italianTopic).toBeDefined();
  await italianTopic!.trigger('click');
  const messages = wrapper.findAll(answerBody);
  expect(messages.at(-2)!.text()).toBe(old);
  expectCopy(messages.at(-1)!.text(),
    'Nuovo argomento avviato. La prossima domanda non userà il contesto precedente. La cronologia resta visibile.', 'it-IT');
  executeIntentMock.mockResolvedValueOnce({ status: 'NEED_MORE_INFO', intentRecognized: true, message: '服务端正文。' });
  await send(wrapper, 'Show stock');
  expect(wrapper.findAll(answerBody).at(-1)!.text()).toContain('服务端正文。');
});

it.each([
  ['zh-CN', '{b}: {c}万 ({d}%)'],
  ['en-US', '{b}: {c} × 10,000 ({d}%)'],
  ['it-IT', '{b}: {c} × 10.000 ({d}%)'],
] as const)('formats the legacy pie tooltip in %s', async (locale, expected) => {
  setExplicitLocale(locale);
  const wrapper = await mountPage();
  const chart = document.createElement('div');
  chart.id = 'chart-pie-fixture';
  wrapper.element.appendChild(chart);
  const vm = wrapper.vm as unknown as {
    renderChart: (id: string, config: { type: string; data: { series: { name: string; value: number }[] } }) => void;
  };
  setChartOption.mockClear();
  vm.renderChart('pie-fixture', { type: 'pie', data: { series: [{ name: 'Stock', value: 2 }] } });
  expect(setChartOption).toHaveBeenCalledOnce();
  expect(setChartOption.mock.lastCall?.[0].tooltip.formatter).toBe(expected);
});

const clarifyResponse = {
  status: 'NEED_CLARIFICATION',
  intentRecognized: true,
  message: '您想看哪一类？',
  suggestedActions: [
    { actionCode: 'SELECT_INTENT', actionName: '各产品销售额占比' },
    { actionCode: 'SELECT_INTENT', actionName: '各客户采购排名' },
    { actionCode: 'OTHER', actionName: '不该出现' },
  ],
  sessionId: 's1',
};

describe('翻页拒绝', () => {
  it.each([false, true])('无论用文字还是按钮都只展示友好提示 (button=%s)', async (button) => {
    const diagnostic = '分页元数据中的 hasMore 无效，无法安全翻页。';
    const refusal = { status: 'PAGINATION_REFUSED', intentRecognized: true, message: diagnostic, formattedText: diagnostic };
    const wrapper = await mountPage('FACTORY');
    try {
      if (button) {
        executeIntentMock.mockResolvedValueOnce({
          status: 'SUCCESS', intentRecognized: true, intentCode: 'MATERIAL_BATCH_QUERY',
          sessionId: 'page-session', formattedText: '查询完成',
          pagination: { displayPage: 1, pageInfo: { totalPages: null }, token: 'current-page', canGoNext: true },
        });
        await send(wrapper, '查询批次');
        expect(wrapper.text()).toContain('第 1 页');
      }
      executeIntentMock.mockResolvedValueOnce(refusal);
      if (button) {
        const next = wrapper.findAll('button').find(candidate => candidate.text() === '下一页');
        expect(next).toBeDefined();
        await next!.trigger('click');
        await flushPromises();
        expect(executeIntentMock.mock.lastCall?.[2]).toMatchObject({ pageAction: 'NEXT', paginationToken: 'current-page' });
      } else {
        await send(wrapper, '下一页');
      }
      expect(wrapper.text()).toContain('这页数据翻不了，请重新问一次。');
      expect(wrapper.text()).not.toContain('hasMore');
      expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
    }
  });
});

describe('PR2 ①: 路由', () => {
  it('咨询页选了数据源: 不调 Java executeIntent, 直接走 Python 流式', async () => {
    const w = await mountPage('FACTORY');
    (w.vm as unknown as Vm).selectedUploadId = 1;
    await flushPromises();
    await send(w, '各产品的销售额占比是多少？用图表展示');
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
  });

  it.each([false, true])('动作词开头的问题依照当前来源路由 (选表=%s)', async selected => {
    executeIntentMock.mockResolvedValue({
      status: 'READ_MODE_WRITE_BLOCKED', intentRecognized: true, aiMode: 'READ',
      message: '这是操作类请求，请切换到【操作】页处理。', sessionId: 's',
    });
    const w = await mountPage('FACTORY');
    if (selected) (w.vm as unknown as Vm).selectedUploadId = 1;
    await flushPromises();
    await send(w, '给五花肉入库 200kg');
    await send(w, '新增一个客户');
    expect(executeIntentMock).toHaveBeenCalledTimes(selected ? 0 : 2);
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(selected ? 2 : 0);
    w.unmount();
  });

  it('选表后停用先前系统结果的翻页和图表说明', async () => {
    executeIntentMock.mockResolvedValueOnce({
      status: 'SUCCESS', intentRecognized: true, intentCode: 'MATERIAL_BATCH_QUERY',
      sessionId: 'page-session', formattedText: '查询完成',
      resultData: { chartGuide: '旧系统图表的数据为790015。' },
      pagination: { displayPage: 1, pageInfo: { totalPages: null }, token: 'current-page', canGoNext: true },
    });
    const w = await mountPage('FACTORY');
    try {
      await send(w, '查询批次');
      expect(w.findAll('button').some(button => button.text() === '下一页')).toBe(true);
      expect(w.get('.depth-chart-guide').text()).toContain('790015');

      (w.vm as unknown as Vm).selectedUploadId = 5246;
      await flushPromises();
      expect(w.findAll('button').some(button => button.text() === '下一页')).toBe(false);
      await send(w, '这张图说明什么');
      expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
      expect(executeIntentMock).toHaveBeenCalledOnce();
      expect(w.text()).not.toContain('关于上一张图');
    } finally {
      w.unmount();
    }
  });

  it('阴性对照: 分析类问题(含「删除」等字眼但不在开头)照常走 Python', async () => {
    const w = await mountPage('FACTORY');
    (w.vm as unknown as Vm).selectedUploadId = 1;
    await flushPromises();
    await send(w, '分析本月销售额，统计新增客户数和删除的订单');
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
  });

  it('阴性对照: 没选数据源仍先问 Java 意图层', async () => {
    executeIntentMock.mockResolvedValue({ status: 'SUCCESS', intentRecognized: true, message: 'ok', sessionId: 's' });
    const w = await mountPage('FACTORY');
    await send(w, '查一下今天的库存');
    expect(executeIntentMock).toHaveBeenCalledTimes(1);
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
  });
});

describe('PR2 ②: 文案清洗接上', () => {
  it('Java 回「还需要 indicator_code」时, 界面不出英文字段名', async () => {
    executeIntentMock.mockResolvedValue({
      status: 'NEED_MORE_INFO', intentRecognized: true,
      message: '还需要以下信息：indicator_code、indicator_codes', sessionId: 's',
    });
    const w = await mountPage('FACTORY');
    await send(w, '随便问问');
    const bodies = w.findAll('[data-testid="aiq-assistant-body"]');
    const last = bodies[bodies.length - 1].text();
    expect(last).toContain('指标');
    expect(last).not.toContain('indicator_code');
  });
});

describe('PR2 ③: 澄清按钮', () => {
  it('只取 SELECT_INTENT, data-testid=suggested-action-N, 点了按该问题发送, 澄清不出反馈', async () => {
    executeIntentMock.mockResolvedValueOnce(clarifyResponse);
    const w = await mountPage('FACTORY');
    await send(w, '看下占比');
    const btns = w.findAll('[data-testid^="suggested-action-"]');
    expect(btns.map((b) => b.text())).toEqual(['各产品销售额占比', '各客户采购排名']);
    expect(btns[0].attributes('data-testid')).toBe('suggested-action-0');
    expect(w.text()).not.toContain('这个回答有用吗');

    executeIntentMock.mockResolvedValueOnce({ status: 'SUCCESS', intentRecognized: true, message: '好的', sessionId: 's' });
    await btns[1].trigger('click');
    await flushPromises();
    expect(executeIntentMock).toHaveBeenCalledTimes(2);
    expect(executeIntentMock.mock.calls[1][1]).toBeDefined();
    expect(JSON.stringify(executeIntentMock.mock.calls[1])).toContain('各客户采购排名');
  });

  it('阴性对照: 无 SELECT_INTENT 时不出按钮', async () => {
    executeIntentMock.mockResolvedValueOnce({ ...clarifyResponse, suggestedActions: [] });
    const w = await mountPage('FACTORY');
    await send(w, '看下占比');
    expect(w.findAll('[data-testid^="suggested-action-"]')).toHaveLength(0);
  });

  it('样式: 竖排、占满列宽、高度不低于 48px', () => {
    const start = AIQUERY_SRC.indexOf('.message-clarify-actions {');
    expect(start).toBeGreaterThan(-1);
    const block = AIQUERY_SRC.slice(start, start + 700);
    expect(block).toContain('flex-direction: column');
    expect(block).toMatch(/\.message-clarify-actions \{[^]*?width: 100%/);
    expect(block).toMatch(/\.clarify-action-btn \{[^]*?width: 100%/);
    expect(block).toContain('min-height: 48px');
  });
});

describe('PR2 ④: 页头数字专员', () => {
  it('页头有头像和「数字专员 · 数据分析」, 消息里仍没有头像', async () => {
    executeIntentMock.mockResolvedValue({ status: 'SUCCESS', intentRecognized: true, message: 'ok', sessionId: 's' });
    const w = await mountPage('FACTORY');
    await send(w, '查一下今天的库存');
    const agent = w.find('[data-testid="header-agent"]');
    expect(agent.exists()).toBe(true);
    expect(agent.text()).toContain('数字专员 · 数据分析');
    expect(agent.find('img').attributes('src')).toMatch(/^\/digital-employees\/\w+\.png$/);
    expect(w.findAll('.message-avatar')).toHaveLength(0);
    expect(w.find('.chat-history').find('img').exists()).toBe(false);
  });
});
