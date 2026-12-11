/**
 * B643 (ACC-R2-1211 item B, prod F006 12-11): 「GB 99999-2030 对冷冻虾仁菌落总数的限量是多少」在咨询页
 * 落到通用分析的选表兜底 (「195 张候选表，请手动选择」), 没有「无依据」。
 *
 * 守的性质: Java 没认出时要不要续接上传分析, 只由响应里的结构化状态决定 ——
 *   带知识库无依据终态 (kbOutcome) ⇒ 就地说明, 0 次通用分析;
 *   不带 ⇒ #2268 的合法续接, 恰好 1 次且自动选表。
 * 与正文措辞、有没有候选按钮都无关 (两条对照各钉一个方向)。
 *
 * 入口是真实页面: 挂载 AIQuery → 输入 → 发送。桩只打在 HTTP 边界:
 * Java 走真实 executeIntent → request.post; 通用分析走真实 chatAnalysisStream → fetch。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { setExplicitLocale } from '@/i18n/preferences';

const h = vi.hoisted(() => ({
  routeMock: { query: {} as Record<string, string> },
  authState: { factoryId: 'F006', businessDomain: 'FACTORY', user: { id: 1, factoryType: 'FACTORY' } } as Record<string, unknown>,
  post: vi.fn(),
  uploads: [] as unknown[],
}));

vi.mock('@/api/request', () => {
  const ok = async () => ({ success: true, data: null });
  const request = { post: h.post, get: vi.fn(ok), put: vi.fn(ok), patch: vi.fn(ok), delete: vi.fn(ok) };
  return {
    default: request,
    post: h.post, get: request.get, put: request.put, patch: request.patch, del: request.delete,
    adminGet: request.get, adminPost: h.post, adminPut: request.put, adminDel: request.delete,
    extractGateDiagnoses: () => [],
  };
});
vi.mock('@/api/smartbi', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/smartbi')>(),
  getUploadHistory: vi.fn(async () => ({ success: true, data: h.uploads })),
  deduplicateUploads: vi.fn((uploads: unknown[]) => uploads),
  logFeedback: vi.fn(async () => true),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => h.authState }));
vi.mock('vue-router', () => ({
  useRoute: () => h.routeMock,
  useRouter: () => ({ push: vi.fn() }),
}));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }) },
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

const EXECUTE_PATH = '/F006/ai-intents/execute';
const STREAM_PATH = '/api/chat/general-analysis-stream';
/** 线上这一问续接后页面收到的原文 (upload_catalog_too_large)。 */
const TABLE_PICKER = '有 195 张候选表，超出自动选表可比较的范围。请手动选择一张表。';
const NO_BASIS = '知识库中没有找到这个问题的确切依据，无法确认。请核对名称或编号后重新提问，或查阅官方原文。';
const UPLOAD = { id: 5246, fileName: '八款产品.xlsx', rowCount: 8, status: 'COMPLETED', createdAt: '2026-11-01' };

let javaResponse: Record<string, unknown>;
let streamBodies: Array<Record<string, unknown>>;

function executeCalls() {
  return h.post.mock.calls.filter(call => call[0] === EXECUTE_PATH);
}

/**
 * 主线 473ded2e96 起: 本轮绑定了具体来源 → 直接走上传分析, 不问 Java;
 * 没绑定 (「全部数据」) → 先问 Java, Java 的澄清/没认出都不再续接上传分析。
 * bind=true 用页面上真实的来源选择器选中那张上传表。
 */
async function ask(query: string, bind = false) {
  usePermissionStore().setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs }, attachTo: document.body });
  await flushPromises();
  if (bind) {
    const picker = wrapper.get<HTMLSelectElement>('select.data-source-select');
    picker.element.value = String(UPLOAD.id);
    await picker.trigger('change');
    await flushPromises();
  }
  const vm = wrapper.vm as unknown as Vm;
  vm.inputQuery = query;
  await vm.handleSendMessage();
  // 通用分析是真实的 fetch 读流, 多让几轮微任务把流读完
  for (let i = 0; i < 5; i += 1) await flushPromises();
  const body = wrapper.findAll('[data-testid="aiq-assistant-body"]').at(-1)?.text() ?? '';
  const buttons = wrapper.findAll('[data-testid^="suggested-action-"]').map(b => b.text());
  wrapper.unmount();
  return { body, buttons };
}

beforeEach(() => {
  setActivePinia(createPinia());
  sessionStorage.clear();
  localStorage.clear();
  setExplicitLocale('zh-CN');
  h.uploads = [UPLOAD];
  streamBodies = [];
  h.post.mockReset();
  h.post.mockImplementation(async (url: string) => (
    url === EXECUTE_PATH ? { success: true, data: javaResponse } : { success: true, data: null }
  ));
  vi.stubGlobal('fetch', vi.fn(async (input: unknown, init?: { body?: string }) => {
    const url = String(input);
    if (!url.endsWith(STREAM_PATH)) return new Response('{}', { status: 404 });
    streamBodies.push(JSON.parse(init?.body ?? '{}'));
    const done = JSON.stringify({ success: true, answer: TABLE_PICKER, charts: [] });
    return new Response(`event: done\ndata: ${done}\n\n`, {
      status: 200, headers: { 'Content-Type': 'text/event-stream' },
    });
  }));
});

afterEach(() => {
  setExplicitLocale(undefined);
  document.body.innerHTML = '';
  vi.unstubAllGlobals();
});

describe('B643 没认出的问题: 知识库无依据就地说明, 不续接也不出无关候选', () => {
  it.each([
    ['修后服务端的形状: 只有说明, 不带候选', NO_BASIS, [] as string[]],
    ['措辞无关: 换一句话也是终态', '没有查到可引用的条款。', [] as string[]],
    ['候选无关: 旧服务端带着候选也不续接', NO_BASIS, ['质检退回单']],
  ])('知识库无依据是终态 (%s)', async (_name, message, candidates) => {
    javaResponse = {
      status: 'NEED_CLARIFICATION', intentRecognized: false, intentCode: null, intentName: null,
      message, formattedText: message, kbOutcome: 'cannot_confirm',
      suggestedActions: candidates.map(actionName => ({ actionCode: 'SELECT_INTENT', actionName })),
    };
    const page = await ask('GB 99999-2030 对冷冻虾仁菌落总数的限量是多少');

    expect(executeCalls()).toHaveLength(1);
    expect(executeCalls()[0][1]).toMatchObject({ mode: 'READ' });
    expect(streamBodies).toHaveLength(0);
    expect(page.body).toContain(message);
    expect(page.body).not.toContain('候选表');
    expect(page.buttons).toEqual(candidates);
  });

  it.each([
    ['Java 放弃, 给了可点的功能候选', '请再说明您想查询或办理什么。', ['查询当前库存']],
    ['Java 放弃, 没有候选', '这句话没有对应系统功能。', [] as string[]],
    // 只看结构化状态: 正文里出现「无依据」那句话但没有 kbOutcome, 仍是普通的没认出
    ['正文像无依据但没有结构化状态', NO_BASIS, [] as string[]],
  ])('没有知识库终态的没认出: 没绑定来源时显示 Java 的说明, 不续接 (%s)', async (_name, message, candidates) => {
    javaResponse = {
      status: 'NEED_CLARIFICATION', intentRecognized: false, intentCode: null, intentName: null,
      message, formattedText: message,
      suggestedActions: candidates.map(actionName => ({ actionCode: 'SELECT_INTENT', actionName })),
    };
    const page = await ask('结合销售收入和销量分析贡献');

    expect(executeCalls()).toHaveLength(1);
    expect(executeCalls()[0][1]).toMatchObject({ mode: 'READ' });
    expect(streamBodies).toHaveLength(0);
    expect(page.body).toContain(message);
    expect(page.body).not.toContain('候选表');
    expect(page.buttons).toEqual(candidates);
  });

  it('数据问题的阳性对照: 绑定了上传表就直接走上传分析一次, 不经 Java', async () => {
    javaResponse = { status: 'NEED_CLARIFICATION', intentRecognized: false, message: '不该被用到' };
    const page = await ask('结合销售收入和销量分析贡献', true);

    expect(executeCalls()).toHaveLength(0);
    expect(streamBodies).toHaveLength(1);
    expect(streamBodies[0]).toMatchObject({ query: '结合销售收入和销量分析贡献' });
    expect(page.body).toContain(TABLE_PICKER);
  });

  it('有引用的真实法规回答原样显示, 不续接', async () => {
    const answer = '一级召回应在发现食品安全风险后24小时内启动 [1]\n依据：[1]《食品召回管理办法》第九条、第十一条';
    javaResponse = {
      status: 'COMPLETED', intentRecognized: false, intentCode: null, intentName: null,
      message: answer, formattedText: answer,
      resultData: { path: 'kb-answer', grounded: true, citations: [{ n: 1, id: 42108 }] },
    };
    const page = await ask('食品召回管理办法里一级召回要在多长时间内启动？');

    expect(executeCalls()).toHaveLength(1);
    expect(streamBodies).toHaveLength(0);
    expect(page.body).toContain('24小时内启动');
    expect(page.body).toContain('第九条');
  });

  it('认出了功能的合法澄清保留候选, 不续接', async () => {
    javaResponse = {
      status: 'NEED_CLARIFICATION', intentRecognized: true, intentCode: 'INVENTORY_QUERY', intentName: '查询当前库存',
      message: '您是要查询当前库存，还是查询库存流水？', formattedText: '',
      suggestedActions: [
        { actionCode: 'SELECT_INTENT', actionName: '查询当前库存' },
        { actionCode: 'SELECT_INTENT', actionName: '查询库存流水' },
      ],
    };
    const page = await ask('看下库存');

    expect(executeCalls()).toHaveLength(1);
    expect(streamBodies).toHaveLength(0);
    expect(page.body).toContain('您是要查询当前库存');
    expect(page.buttons).toEqual(['查询当前库存', '查询库存流水']);
  });

  it('没有任何上传数据时, 没认出就显示 Java 的说明, 不发通用分析', async () => {
    h.uploads = [];
    javaResponse = {
      status: 'NEED_CLARIFICATION', intentRecognized: false, intentCode: null, intentName: null,
      message: '这句话没有对应系统功能。', formattedText: '',
    };
    const page = await ask('结合销售收入和销量分析贡献');

    expect(executeCalls()).toHaveLength(1);
    expect(streamBodies).toHaveLength(0);
    expect(page.body).toContain('这句话没有对应系统功能。');
  });
});
