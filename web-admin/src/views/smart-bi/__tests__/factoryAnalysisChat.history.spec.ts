/**
 * B335-FA: FactoryAnalysisChat answer read-back (mounted component, real helpers,
 * only the network edge mocked). The read mock replays exactly what the PUT mock
 * received, the way the server returns it under an unchanged permission.
 */
import { defineComponent } from 'vue';
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { StoredAskMessage } from '@/api/smartbi/askHistory';

const h = vi.hoisted(() => ({
  auth: null as { factoryId: string; currentRole: string; user: { id: number } } | null,
  post: vi.fn(),
  uploads: vi.fn(),
  read: vi.fn(),
  save: vi.fn(),
  route: { query: {} as Record<string, unknown> },
}));

vi.mock('@/store/modules/auth', async () => {
  const { reactive } = await import('vue');
  h.auth = reactive({ factoryId: 'F006', currentRole: 'factory_super_admin', user: { id: 1309 } });
  return { useAuthStore: () => h.auth };
});
vi.mock('@/api/smartbi/factory-analysis', async () => {
  const actual = await vi.importActual<typeof import('@/api/smartbi/factory-analysis')>('@/api/smartbi/factory-analysis');
  return { ...actual, postFactoryAnalysis: h.post };
});
vi.mock('@/api/smartbi/askHistory', () => ({ readAskHistory: h.read, saveAskHistoryMessage: h.save }));
vi.mock('@/api/smartbi/upload', () => ({ getUploadHistory: h.uploads }));
vi.mock('vue-router', () => ({ useRoute: () => h.route }));
vi.mock('../FactoryChartCanvas.vue', () => ({
  default: defineComponent({
    name: 'FactoryChartCanvasStub',
    emits: ['ready', 'click'],
    props: { option: { type: Object, required: true }, fullCategoryLabels: Boolean },
    mounted() {
      // Like the real canvas, rendering decorates the option it was given.
      (this.option as Record<string, unknown>).grid = { containLabel: true };
    },
    template: '<div data-testid="rendered-factory-chart">{{ option.title?.text }}</div>',
  }),
}));
vi.mock('../FactoryChartDetails.vue', () => ({ default: defineComponent({ template: '<div />' }) }));
vi.mock('@/components/smartbi/PeriodSelector.vue', () => ({ default: defineComponent({ template: '<div />' }) }));

import FactoryAnalysisChat from '../FactoryAnalysisChat.vue';

const response = () => ({
  success: true,
  message: 'ok',
  data: {
    factoryId: 'F006', source: 'business', sourceLabel: '业务系统', analysisSubject: null,
    analysisScopeLabel: '全厂范围', question: '本月销售', status: 'answered', answer: '本月销售额 ¥12,345。',
    selectedIds: ['sales'], cacheToken: 'fa-tok',
    recommendations: [{
      id: 'sales', title: '销售额趋势', metric: '销售额', domain: '销售', priority: 'required', reason: 'r', source: '业务系统', unit: '元',
      findings: { good: [], attention: [], suggestions: [] },
      chart: { chartType: 'line', echartsOption: { title: { text: '销售额趋势' }, series: [{ data: [12345] }] } },
      kpis: [{ label: '销售额', value: 12345, unit: '元' }], tableData: [],
      detailContext: { id: 'detail-sales', expiresAt: '2099-01-01T00:00:00Z' },
    }],
    catalog: [], facts: [{ id: 'f1', label: '销售额', value: 12345, unit: '元', source: '业务系统' }],
    limitations: [], sourceErrors: [], followUpQuestions: ['按周看'], contextId: 'ctx', subjects: [],
    period: { label: '全部历史', year: 2026, periodType: 'all', startMonth: 1, endMonth: 12 },
  },
});

const MAIN_KEY = 'smartbi.factoryAnalysisSessionId.main.F006.1309';
const DRAWER_KEY = 'smartbi.factoryAnalysisSessionId.blacklake.F006.1309';
let saved: Array<{ sessionId: string; seq: number; message: StoredAskMessage }> = [];
let wrapper: VueWrapper | null = null;

beforeEach(() => {
  sessionStorage.clear();
  h.auth!.factoryId = 'F006'; h.auth!.currentRole = 'factory_super_admin'; h.auth!.user = { id: 1309 };
  h.route.query = {};
  saved = [];
  h.post.mockReset().mockResolvedValue(response());
  h.uploads.mockReset().mockResolvedValue({ success: true, data: [] });
  h.read.mockReset().mockResolvedValue({ status: 'empty' });
  h.save.mockReset().mockImplementation(async (sessionId: string, seq: number, message: StoredAskMessage) => {
    saved.push({ sessionId, seq, message: JSON.parse(JSON.stringify(message)) });
    return true;
  });
});
afterEach(() => { wrapper?.unmount(); wrapper = null; });

const debounce = () => new Promise(resolve => setTimeout(resolve, 450));

async function mountChat(props: Record<string, unknown> = {}) {
  wrapper = mount(FactoryAnalysisChat, { props, global: { plugins: [ElementPlus] } });
  await flushPromises();
  return wrapper;
}

async function ask(page: VueWrapper, text = '本月销售') {
  await page.get('[data-testid="factory-analysis-input"]').setValue(text);
  await page.get('form').trigger('submit');
  await flushPromises();
}

/** Server read-back of what was saved (last write per message id, by seq). */
function readBack(): { status: 'ok'; messages: StoredAskMessage[]; priceMasked: boolean } {
  const latest = new Map<string, { seq: number; message: StoredAskMessage }>();
  for (const entry of saved) latest.set(entry.message.id, entry);
  const messages = [...latest.values()].sort((a, b) => a.seq - b.seq).map(entry => entry.message);
  return { status: 'ok', messages, priceMasked: false };
}

describe('FactoryAnalysisChat answer read-back (B335-FA)', () => {
  it('writes the structured answer, reads it back after remount with charts, and does not write it again', async () => {
    let page = await mountChat();
    expect(h.read).not.toHaveBeenCalled(); // no session yet
    await ask(page);
    await debounce();
    const sessionId = sessionStorage.getItem(MAIN_KEY);
    expect(sessionId).toMatch(/^[A-Za-z0-9-]{8,64}$/);
    const answer = saved.find(entry => entry.message.role === 'assistant')!;
    expect(answer.sessionId).toBe(sessionId);
    expect(answer.message.source).toBe('factory-analysis');
    expect(answer.message.content).toBe('本月销售额 ¥12,345。');
    const factoryAnswer = answer.message.factoryAnswer as Record<string, any>;
    expect(factoryAnswer.status).toBe('answered');
    expect(factoryAnswer.recommendations[0].chart.echartsOption.title.text).toBe('销售额趋势');
    expect(factoryAnswer.facts[0].value).toBe(12345);
    expect(factoryAnswer.metadata.periodLabel).toBe('全部历史');
    expect(factoryAnswer.followUps).toEqual(['按周看']);
    const question = saved.find(entry => entry.message.role === 'user')!;
    expect(question.message.factoryAnswer).toBeUndefined();

    page.unmount();
    wrapper = null;
    const writesBefore = h.save.mock.calls.length;
    h.read.mockResolvedValue(readBack());
    page = await mountChat();
    expect(h.read).toHaveBeenCalledWith(sessionId, expect.anything());
    expect(page.findAll('[data-testid="factory-analysis-answer"]').at(-1)!.text()).toBe('本月销售额 ¥12,345。');
    expect(page.findAll('[data-testid="rendered-factory-chart"]').map(chart => chart.text())).toEqual(['销售额趋势']);
    expect(page.get('[data-testid="factory-analysis-facts"]').text()).toContain('12345');
    expect(page.find('[data-testid="factory-analysis-permission-changed"]').exists()).toBe(false);
    // The restored chart rendered (and decorated its copy): no write-back, neither debounced nor on unmount.
    await debounce();
    page.unmount();
    wrapper = null;
    expect(h.save.mock.calls.length).toBe(writesBefore);
  });

  it('a permission-downgraded read-back shows the masked text and the hint, no charts or facts', async () => {
    sessionStorage.setItem(MAIN_KEY, 'aaaaaaaa-1111-2222-3333-444444444444');
    h.read.mockResolvedValue({
      status: 'ok', priceMasked: true,
      messages: [
        { id: 'u-1', role: 'user', content: '本月销售', source: 'factory-analysis', query: '本月销售' },
        { id: 'a-1', role: 'assistant', content: '本月销售额 ¥[已隐藏]。', source: 'factory-analysis', cacheToken: 'fa-tok',
          priceMasked: true, factoryAnswerRemoved: true },
      ],
    });
    const page = await mountChat();
    expect(page.findAll('[data-testid="factory-analysis-answer"]').at(-1)!.text()).toBe('本月销售额 ¥[已隐藏]。');
    expect(page.get('[data-testid="factory-analysis-permission-changed"]').text()).toBe('权限已变更，请重新提问。');
    expect(page.findAll('[data-testid="rendered-factory-chart"]')).toHaveLength(0);
    expect(page.find('[data-testid="factory-analysis-facts"]').exists()).toBe(false);
    expect(page.text()).not.toContain('12345');
    await debounce();
    expect(h.save).not.toHaveBeenCalled();
  });

  it('keys are per entry and identity: the Blacklake drawer never reads the main page session', async () => {
    sessionStorage.setItem(MAIN_KEY, 'aaaaaaaa-1111-2222-3333-444444444444');
    h.read.mockResolvedValue({ status: 'ok', priceMasked: false, messages: [] });
    await mountChat({ blacklake: true });
    expect(h.read).not.toHaveBeenCalled();
    expect(sessionStorage.getItem(DRAWER_KEY)).toBeNull();
    wrapper!.unmount();
    wrapper = null;
    sessionStorage.setItem(DRAWER_KEY, 'bbbbbbbb-1111-2222-3333-444444444444');
    await mountChat({ blacklake: true });
    expect(h.read).toHaveBeenCalledTimes(1);
    expect(h.read.mock.calls[0]![0]).toBe('bbbbbbbb-1111-2222-3333-444444444444');
  });

  it('ACC-0539: N questions in a row with slow answers -> N assistant messages written', async () => {
    // Live shape: the answer arrives well after the 400 ms debounce of the question push.
    const pendingAnswers: Array<() => void> = [];
    h.post.mockImplementation(() => new Promise(resolve => { pendingAnswers.push(() => resolve(response())); }));
    const page = await mountChat();
    for (const text of ['2026年10月各产品销售额', '按周看', '哪个产品最高']) {
      await ask(page, text);
      await debounce(); // question written while the answer is still loading
      pendingAnswers.shift()!();
      await flushPromises();
      await debounce();
    }
    const assistants = new Set(saved.filter(entry => entry.message.role === 'assistant').map(entry => entry.message.id));
    const users = new Set(saved.filter(entry => entry.message.role === 'user').map(entry => entry.message.id));
    expect(users.size).toBe(3);
    expect(assistants.size).toBe(3);
    for (const entry of saved.filter(item => item.message.role === 'assistant')) {
      expect((entry.message.factoryAnswer as Record<string, unknown>).status).toBe('answered');
    }
  });

  it('ACC-0539: the answer is written the moment it completes, before any debounce or refresh', async () => {
    let finish: () => void = () => undefined;
    h.post.mockImplementation(() => new Promise(resolve => { finish = () => resolve(response()); }));
    const page = await mountChat();
    await ask(page);
    await debounce();
    expect(saved.filter(entry => entry.message.role === 'assistant')).toHaveLength(0);
    finish();
    await flushPromises();
    // Written as soon as the answer completes: no debounce, and no reliance on pagehide
    // (an unload cannot carry a body over keepalive's 64 KB; chart answers often are).
    const answer = saved.find(entry => entry.message.role === 'assistant');
    expect(answer?.message.content).toBe('本月销售额 ¥12,345。');
    expect((answer?.message.factoryAnswer as Record<string, unknown>).status).toBe('answered');
    // A refresh right then (pagehide) does not write it twice.
    const writes = h.save.mock.calls.length;
    window.dispatchEvent(new Event('pagehide'));
    await flushPromises();
    expect(h.save.mock.calls.length).toBe(writes);
  });

  it('switching identity clears the screen and reads only the new identity session', async () => {
    sessionStorage.setItem(MAIN_KEY, 'aaaaaaaa-1111-2222-3333-444444444444');
    sessionStorage.setItem('smartbi.factoryAnalysisSessionId.main.F006.2000', 'cccccccc-1111-2222-3333-444444444444');
    h.read.mockImplementation(async (sessionId: string) => ({
      status: 'ok', priceMasked: false,
      messages: [{ id: `a-${sessionId.slice(0, 4)}`, role: 'assistant', content: `answer ${sessionId.slice(0, 4)}`, source: 'factory-analysis' }],
    }));
    const page = await mountChat();
    expect(page.findAll('[data-testid="factory-analysis-answer"]').map(node => node.text())).toEqual(['answer aaaa']);
    h.auth!.user = { id: 2000 };
    await flushPromises();
    expect(page.findAll('[data-testid="factory-analysis-answer"]').map(node => node.text())).toEqual(['answer cccc']);
    expect(h.read.mock.calls.map(call => call[0])).toEqual([
      'aaaaaaaa-1111-2222-3333-444444444444', 'cccccccc-1111-2222-3333-444444444444']);
  });
});
