/**
 * B335: 问数答复刷新/重挂载回读。真实 AIQuery 组件挂载, 只 mock 回读/保存接口与外围依赖。
 * 守: 挂载 -> 按本身份会话回读 -> 正文/图表/缓存档/反馈恢复; 换身份不显示也不回读他人会话;
 * 完成的答复写回本会话且不带临时状态。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import type { StoredAskMessage, AskHistoryRead } from '@/api/smartbi/askHistory';

const readMock = vi.fn<(sessionId: string) => Promise<AskHistoryRead>>();
const saveMock = vi.fn<(sessionId: string, seq: number, message: StoredAskMessage) => Promise<boolean>>(async () => true);

vi.mock('@/api/smartbi/askHistory', () => ({
  readAskHistory: (sessionId: string) => readMock(sessionId),
  saveAskHistoryMessage: (sessionId: string, seq: number, message: StoredAskMessage) => saveMock(sessionId, seq, message),
}));
vi.mock('@/api/smartbi/intent-chat', () => ({
  executeIntent: vi.fn(),
  confirmIntentAction: vi.fn(),
  fetchCachedXlsx: vi.fn(),
  submitIntentFeedback: vi.fn(async () => true),
}));
vi.mock('@/api/smartbi', () => ({
  chatAnalysis: vi.fn(async () => ({ success: false })),
  chatAnalysisStream: vi.fn(() => ({ abort: vi.fn() })),
  getUploadHistory: vi.fn(async () => []),
  deduplicateUploads: vi.fn(async () => ({})),
  logFeedback: vi.fn(async () => ({})),
}));
vi.mock('@/api/smartbi/uploadEntry', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/smartbi/uploadEntry')>(),
  getUploadEntryEnabled: vi.fn(async () => false),
  uploadEntryBlockedForViewer: () => false,
}));
vi.mock('@/store/modules/auth', async () => {
  const { reactive } = await import('vue');
  const state = reactive({ factoryId: 'F001', businessDomain: 'FACTORY', user: { id: 1 } });
  return { useAuthStore: () => state, __authState: state };
});
vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: vi.fn() }),
}));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn(), on: vi.fn() }) },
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

import AIQuery from '../AIQuery.vue';
import * as authModule from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';

const auth = (authModule as unknown as { __authState: { factoryId: string; user: { id: number } } }).__authState;

const globalStubs = {
  'el-button': { props: ['disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>' },
  'el-link': { template: '<a><slot /></a>' },
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': { template: '<input />' },
  'el-autocomplete': { template: '<div class="el-autocomplete"><slot :item="{ value: \'\' }" /></div>' },
  'el-tag': { template: '<span><slot /></span>' },
  'el-tooltip': { template: '<div><slot /></div>' },
  'el-table': { template: '<table><slot /></table>' },
  'el-table-column': { template: '<td><slot /></td>' },
  'el-select': { template: '<select><slot /></select>' },
  'el-option': { template: '<option><slot /></option>' },
  'el-switch': { template: '<input type="checkbox" />' },
  'el-empty': { template: '<div><slot /></div>' },
  'el-alert': { template: '<div><slot /></div>' },
  'el-segmented': { props: ['modelValue', 'options'], template: '<div />' },
};

interface Msg {
  id: string;
  role: string;
  content: string;
  timestamp: Date;
  loading?: boolean;
  cacheToken?: string;
  feedbackValue?: number;
  chartConfig?: unknown;
}
const history = (wrapper: VueWrapper) => (wrapper.vm as unknown as { chatHistory: Msg[] }).chatHistory;

const keyFor = (factory: string, user: number) => `smartbi.chatSessionId.${factory}.${user}`;
const CHART = { type: 'bar', title: '鸡排产量', option: { series: [{ type: 'bar', data: [120] }] } };
const A_ANSWER: StoredAskMessage = {
  id: 'a-100', role: 'assistant', content: 'A 用户的答复：鸡排产量 120 件', timestamp: '2026-12-11T08:00:00.000Z',
  chartConfig: CHART, cacheToken: 'tok-a', feedbackValue: 1, logId: 7,
};
const A_QUESTION: StoredAskMessage = { id: 'u-100', role: 'user', content: '鸡排产量多少', timestamp: '2026-12-11T07:59:59.000Z' };

async function mountPage(): Promise<VueWrapper> {
  usePermissionStore().setRole('factory_super_admin', auth.factoryId, 'FACTORY', auth.user.id, { skipDbLoad: true });
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  await flushPromises();
  await flushPromises();
  return wrapper;
}

describe('AIQuery 问数答复回读 (B335)', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
    auth.factoryId = 'F001';
    auth.user.id = 1;
    readMock.mockReset();
    saveMock.mockClear();
  });
  afterEach(() => { vi.useRealTimers(); document.body.innerHTML = ''; });

  it('挂载后按本身份会话回读并渲染正文、图表、缓存档与反馈状态', async () => {
    sessionStorage.setItem(keyFor('F001', 1), 'sess-a');
    readMock.mockResolvedValue({ status: 'ok', messages: [A_QUESTION, A_ANSWER], priceMasked: false });
    const wrapper = await mountPage();

    expect(readMock).toHaveBeenCalledWith('sess-a');
    const restored = history(wrapper).find(m => m.id === 'a-100')!;
    expect(restored.content).toBe(A_ANSWER.content);
    expect(restored.chartConfig).toEqual(CHART);
    expect(restored.cacheToken).toBe('tok-a');
    expect(restored.feedbackValue).toBe(1);
    expect(restored.timestamp).toBeInstanceOf(Date);
    expect(wrapper.html()).toContain('A 用户的答复');
    expect(wrapper.html()).toContain('鸡排产量多少');
    expect(wrapper.find('#chart-a-100').exists()).toBe(true);
    const feedback = wrapper.findAll('[data-testid="aiq-feedback"]');
    expect(feedback.length).toBeGreaterThan(0);
    expect(feedback.at(-1)!.find('[aria-pressed="true"]').exists()).toBe(true);
    // 回读本身不触发回写 (签名一致)。
    await new Promise(resolve => setTimeout(resolve, 450));
    expect(saveMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('换身份清掉屏上旧答复, 只回读新身份自己的会话', async () => {
    sessionStorage.setItem(keyFor('F001', 1), 'sess-a');
    sessionStorage.setItem(keyFor('F001', 2), 'sess-b');
    readMock.mockImplementation(async (sessionId: string) => sessionId === 'sess-a'
      ? { status: 'ok', messages: [A_QUESTION, A_ANSWER], priceMasked: false }
      : { status: 'empty' });
    const wrapper = await mountPage();
    expect(wrapper.html()).toContain('A 用户的答复');

    auth.user.id = 2;
    await flushPromises();
    await flushPromises();
    expect(readMock).toHaveBeenLastCalledWith('sess-b');
    expect(readMock.mock.calls.map(call => call[0])).toEqual(['sess-a', 'sess-b']);
    expect(history(wrapper).map(m => m.id)).toEqual(['welcome']);
    expect(wrapper.html()).not.toContain('A 用户的答复');
    await new Promise(resolve => setTimeout(resolve, 450));
    expect(saveMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('没有本身份会话时不回读; 完成的答复写回本会话且不带临时状态', async () => {
    const wrapper = await mountPage();
    expect(readMock).not.toHaveBeenCalled();
    sessionStorage.setItem(keyFor('F001', 1), 'sess-new');
    history(wrapper).push(
      { id: 'u-1', role: 'user', content: '昨天产量', timestamp: new Date() },
      { id: 'a-1', role: 'assistant', content: '昨天产量 88 件', timestamp: new Date(), loading: true },
    );
    await new Promise(resolve => setTimeout(resolve, 450));
    expect(saveMock.mock.calls.map(call => call[2].id)).toEqual(['u-1']);
    const answer = history(wrapper).find(m => m.id === 'a-1')!;
    answer.loading = false;
    answer.cacheToken = 'tok-1';
    await new Promise(resolve => setTimeout(resolve, 450));
    const saved = saveMock.mock.calls.find(call => call[2].id === 'a-1')!;
    expect(saved[0]).toBe('sess-new');
    expect(saved[2]).toMatchObject({ role: 'assistant', content: '昨天产量 88 件', cacheToken: 'tok-1' });
    expect(saved[2]).not.toHaveProperty('loading');
    expect(saveMock.mock.calls.some(call => call[2].id === 'welcome')).toBe(false);
    wrapper.unmount();
  });

  it('回读时被遮盖的答复点反馈后只写回反馈状态, 不把遮盖后的正文写回去', async () => {
    sessionStorage.setItem(keyFor('F001', 1), 'sess-a');
    const masked: StoredAskMessage = {
      id: 'a-100', role: 'assistant', content: '销售额（已隐藏）', timestamp: '2026-12-11T08:00:00.000Z',
      cacheToken: 'tok-a', feedbackValue: 1, feedbackTarget: 'cache', priceMasked: true,
    };
    const plain: StoredAskMessage = { ...A_ANSWER, id: 'a-200', content: '鸡排产量 120 件' };
    readMock.mockResolvedValue({ status: 'ok', messages: [A_QUESTION, masked, plain], priceMasked: true });
    const wrapper = await mountPage();
    expect(wrapper.html()).toContain('销售额（已隐藏）');
    await new Promise(resolve => setTimeout(resolve, 450));
    expect(saveMock).not.toHaveBeenCalled();

    history(wrapper).find(m => m.id === 'a-100')!.feedbackValue = -1;
    history(wrapper).find(m => m.id === 'a-200')!.feedbackValue = -1;
    await new Promise(resolve => setTimeout(resolve, 450));
    const saved = Object.fromEntries(saveMock.mock.calls.map(call => [call[2].id, call[2]]));
    // 被遮盖的那条: 只有身份 + 遮盖标记 + 反馈字段, 没有正文和其它已存字段。
    expect(saved['a-100']).toEqual({
      id: 'a-100', role: 'assistant', content: '', priceMasked: true, feedbackTarget: 'cache', feedbackValue: -1,
    });
    expect(JSON.stringify(saved['a-100'])).not.toContain('已隐藏');
    // 对照: 没被遮盖的那条照常整条写回。
    expect(saved['a-200']).toMatchObject({ content: '鸡排产量 120 件', feedbackValue: -1, cacheToken: 'tok-a' });
    expect(saved['a-200']).not.toHaveProperty('priceMasked');
    wrapper.unmount();
  });
});
