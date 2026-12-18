/**
 * AI 读写分离 P2 (2026-07-23): 咨询/操作 双 tab 行为测试。
 * - 咨询 tab 发 mode=READ; 操作 tab 发 mode=OPERATE (独立 session)
 * - READ_MODE_WRITE_BLOCKED → 拦截卡 (前往操作页自动重发 / 只读账号提示)
 * - WRITE_CONFIRM_REQUIRED (操作 tab) → 自动 previewOnly 重发, 渲染操作预览卡
 * - 无写权限账号 → 不渲染 tabs UI
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { setExplicitLocale } from '@/i18n/preferences';

const executeIntentMock = vi.fn();
const confirmIntentActionMock = vi.fn();
const chatAnalysisStreamMock = vi.fn(() => ({ abort: vi.fn() }));
const getUploadHistoryMock = vi.fn();
vi.mock('@/api/smartbi/intent-chat', () => ({
  executeIntent: (...args: unknown[]) => executeIntentMock(...args),
  confirmIntentAction: (...args: unknown[]) => confirmIntentActionMock(...args),
  fetchCachedXlsx: vi.fn(),
  submitIntentFeedback: vi.fn(async () => true),
}));

vi.mock('@/api/smartbi', () => ({
  chatAnalysis: vi.fn(async () => ({ summary: '', charts: [] })),
  chatAnalysisStream: (...args: unknown[]) => chatAnalysisStreamMock(...args),
  getUploadHistory: (...args: unknown[]) => getUploadHistoryMock(...args),
  deduplicateUploads: (rows: unknown[]) => rows,
  logFeedback: vi.fn(async () => ({})),
}));

vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({
    factoryId: 'F001',
    businessDomain: 'FACTORY',
    user: { id: 1 },
  }),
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
  'el-table': { props: ['data'], template: '<table><caption>{{ JSON.stringify(data) }}</caption><slot /></table>' },
  'el-table-column': { template: '<td><slot /></td>' },
  'el-select': { template: '<select><slot /></select>' },
  'el-option': { template: '<option><slot /></option>' },
  'el-switch': { template: '<input type="checkbox" />' },
  'el-empty': { template: '<div><slot /></div>' },
  'el-alert': { template: '<div><slot /></div>' },
  'el-segmented': {
    props: ['modelValue', 'options'],
    emits: ['update:modelValue'],
    template: '<div class="el-segmented" />',
  },
};

interface AIQueryVm {
  inputQuery: string;
  activeAiTab: 'consult' | 'operate';
  selectedUploadId: number | null;
  handleSendMessage: () => Promise<void>;
  setAnalysisContext: (data: unknown[], fields: Array<{ original: string; standard: string }>) => void;
}

function mountWithRole(role: string): Promise<VueWrapper> {
  usePermissionStore().setRole(role, 'F001', 'FACTORY', 1, { skipDbLoad: true });
  const wrapper = mount(AIQuery, { global: { stubs: globalStubs } });
  return flushPromises().then(() => wrapper);
}

async function send(wrapper: VueWrapper, question: string) {
  const vm = wrapper.vm as unknown as AIQueryVm;
  vm.inputQuery = question;
  await vm.handleSendMessage();
  await flushPromises();
}

const successResponse = {
  status: 'SUCCESS',
  intentRecognized: true,
  intentCode: 'MATERIAL_BATCH_QUERY',
  intentName: '原料批次查询',
  message: '查询完成',
  formattedText: '查询完成',
  resultData: null,
};

describe('AIQuery AI read/write tabs (P2)', () => {
  afterEach(() => setExplicitLocale());
  beforeEach(() => {
    setActivePinia(createPinia());
    sessionStorage.clear();
    executeIntentMock.mockReset();
    confirmIntentActionMock.mockReset();
    chatAnalysisStreamMock.mockReset();
    getUploadHistoryMock.mockReset();
    getUploadHistoryMock.mockResolvedValue([]);
    chatAnalysisStreamMock.mockImplementation(() => ({ abort: vi.fn() }));
  });

  it.each([
    '分析销售额的月度变化趋势，标注增长和下降的关键月份',
    '按产品或品类统计销售额排名，找出TOP5和末位产品',
  ])('analyses the selected dataset for the built-in template: %s', async question => {
    const wrapper = await mountWithRole('factory_super_admin');
    const vm = wrapper.vm as unknown as AIQueryVm;
    vm.setAnalysisContext([{ product: '演示产品', revenue: 120 }], []);
    await send(wrapper, question);
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    expect((chatAnalysisStreamMock.mock.calls[0] as unknown[])[0]).toMatchObject({
      query: question, data: [{ product: '演示产品', revenue: 120 }],
    });
    wrapper.unmount();
  });

  it.each(['active', 'search', 'cached'])('shows only product identity fields for the %s catalog', async shape => {
    const rows = [{ name: 'Apple', code: 'A01', unit: 'kg', unitPrice: 100, notes: 'private detail' }];
    const data = shape === 'search' ? { content: rows, totalElements: 1 } : rows;
    executeIntentMock.mockResolvedValue({
      ...successResponse, intentCode: 'PRODUCT_TYPE_QUERY',
      resultData: shape === 'cached' ? null : { data },
      message: shape === 'cached' ? JSON.stringify({ data: { data } }) : 'ok',
    });
    const wrapper = await mountWithRole('factory_super_admin');
    await send(wrapper, '当前有哪些产品？');
    const table = wrapper.get('[data-testid="aiq-table"]').text();
    expect(table).toContain('Apple');
    expect(table).toContain('A01');
    expect(table).toContain('kg');
    expect(wrapper.text()).not.toContain('private detail');
    expect(table).not.toContain('unitPrice');
    wrapper.unmount();
  });

  it('does not interpret another tool’s rows as a product list', async () => {
    executeIntentMock.mockResolvedValue({ ...successResponse, resultData: { data: [{ name: 'Other' }] } });
    const wrapper = await mountWithRole('factory_super_admin');
    await send(wrapper, '当前有哪些原料？');
    expect(wrapper.find('[data-testid="aiq-table"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it('keeps templates without a dataset on the business intent gateway', async () => {
    executeIntentMock.mockResolvedValue(successResponse);
    const wrapper = await mountWithRole('factory_super_admin');
    await send(wrapper, '分析销售额的月度变化趋势，标注增长和下降的关键月份');
    expect(executeIntentMock).toHaveBeenCalledOnce();
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it.each([
    ['W41 计划完成了多少品项', 'REPORT_PRODUCTION'],
    ['W50 计划达成率多少', 'PRODUCTION_PROGRESS_DASHBOARD'],
  ])('offers an unsupported business filter to automatic uploads: %s', async (question, intentCode) => {
    getUploadHistoryMock.mockResolvedValue({ success: true, data: [
      { id: 5335, fileName: '计划品项达成率_按周.xlsx', status: 'COMPLETED', rowCount: 5 },
    ] });
    executeIntentMock.mockResolvedValue({
      status: 'NEED_MORE_INFO', intentRecognized: true, intentCode, aiMode: 'READ',
      resultData: { unsupportedReadFilter: true },
    });
    const wrapper = await mountWithRole('department_admin');
    await send(wrapper, question);
    expect(executeIntentMock).toHaveBeenCalledWith('F001', question, expect.objectContaining({ mode: 'READ' }));
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    expect((chatAnalysisStreamMock.mock.calls[0] as unknown[])[0]).toMatchObject({
      query: question, autoSelectUpload: true, data: undefined, uploadId: undefined,
    });
    wrapper.unmount();
  });

  it.each([successResponse, {
    status: 'NEED_MORE_INFO', aiMode: 'READ', intentRecognized: true, intentCode: 'REPORT_PRODUCTION',
    resultData: { unsupportedReadFilter: true }, requiredPermission: 'production:read',
  }, { status: 'NEED_MORE_INFO', aiMode: 'READ', intentRecognized: true,
    intentCode: 'REPORT_PRODUCTION', message: '请选择查询日期' }])('keeps factory answers and slot prompts', async res => {
    getUploadHistoryMock.mockResolvedValue({ success: true, data: [
      { id: 5335, fileName: '周表.xlsx', status: 'COMPLETED', rowCount: 5 },
    ] });
    executeIntentMock.mockResolvedValue(res);
    const wrapper = await mountWithRole('department_admin');
    await send(wrapper, '昨天的生产进度');
    expect(executeIntentMock).toHaveBeenCalledOnce();
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('passes the selected upload ID to dataset analysis without requiring inline rows', async () => {
    const wrapper = await mountWithRole('factory_super_admin');
    (wrapper.vm as unknown as AIQueryVm).selectedUploadId = 77;
    await send(wrapper, '分析销售额的月度变化趋势，标注增长和下降的关键月份');
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect((chatAnalysisStreamMock.mock.calls[0] as unknown[])[0]).toMatchObject({ uploadId: '77' });
    wrapper.unmount();
  });

  it.each(['system', 'no match', 'clarification', 'transport failure'])('keeps 全部数据 on the READ result (%s)', async mode => {
    await setExplicitLocale('zh-CN');
    getUploadHistoryMock.mockResolvedValue({ success: true, data: [
      { id: 77, fileName: '工时.xlsx', status: 'COMPLETED', rowCount: 100 },
    ] });
    if (mode === 'transport failure') executeIntentMock.mockRejectedValue(new Error('offline'));
    else if (mode === 'no match' || mode === 'clarification') {
      executeIntentMock.mockResolvedValue({
        status: 'NEED_CLARIFICATION', intentRecognized: false,
        message: mode === 'no match' ? '这句话没对上系统功能。' : '请选择您实际想做的操作。',
        suggestedActions: mode === 'clarification'
          ? [{ actionCode: 'SELECT_INTENT', actionName: '利润表' }]
          : [],
      });
    }
    else executeIntentMock.mockResolvedValue({ ...successResponse, intentCode: 'ORDER_LIST', message: '19 张订单' });
    const wrapper = await mountWithRole('factory_super_admin');
    const vm = wrapper.vm as unknown as AIQueryVm;
    expect(vm.selectedUploadId).toBe(0);
    vm.setAnalysisContext([{ unrelated: 9 }], []);
    await send(wrapper, '今天销售订单有几单');
    expect(executeIntentMock).toHaveBeenCalledOnce();
    expect(executeIntentMock).toHaveBeenCalledWith('F001', '今天销售订单有几单', expect.objectContaining({ mode: 'READ' }));
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    if (mode === 'no match') {
      expect(wrapper.text()).toContain('这句话没对上系统功能。');
      expect(wrapper.text()).toContain('换个说法');
    }
    if (mode === 'clarification') {
      expect(wrapper.text()).toContain('请选择您实际想做的操作。');
      expect(wrapper.text()).toContain('换个说法');
      const option = wrapper.get('[data-testid="suggested-action-0"]');
      expect(option.text()).toBe('利润表');
      executeIntentMock.mockResolvedValueOnce(successResponse);
      await option.trigger('click');
      await flushPromises();
      expect(executeIntentMock).toHaveBeenNthCalledWith(2, 'F001', '利润表', expect.objectContaining({ mode: 'READ' }));
      expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    }
    wrapper.unmount();
  });

  it.each(['这周计划达成率多少', 'W41 计划完成了多少品项'])('lets the upload model resolve READ ambiguity on 全部数据: %s', async question => {
    getUploadHistoryMock.mockResolvedValue({ success: true, data: [
      { id: 77, fileName: '周表.xlsx', status: 'COMPLETED', rowCount: 5 },
    ] });
    executeIntentMock.mockResolvedValue({
      status: 'NEED_CLARIFICATION', intentRecognized: false, intentCode: null, aiMode: 'READ',
      suggestedActions: ['效率分析报表', 'KPI指标报表', '生产报表'].map(actionName =>
        ({ actionCode: 'SELECT_INTENT', actionName })),
    });
    const wrapper = await mountWithRole('factory_super_admin');
    await send(wrapper, question);
    expect(executeIntentMock).toHaveBeenCalledOnce();
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    expect((chatAnalysisStreamMock.mock.calls[0] as unknown[])[0]).toMatchObject({ query: question, autoSelectUpload: true });
    wrapper.unmount();
  });

  it.each([
    ['writeNotAllowed', { writeNotAllowed: true }],
    ['aiMode WRITE', { aiMode: 'WRITE' }],
    ['requiredPermission', { requiredPermission: 'smartbi:read' }],
    ['kbOutcome', { kbOutcome: 'cannot_confirm' }],
  ])('keeps a multi-report clarification on the page when it carries %s', async (_label, signal) => {
    getUploadHistoryMock.mockResolvedValue({ success: true, data: [
      { id: 77, fileName: '周表.xlsx', status: 'COMPLETED', rowCount: 5 },
    ] });
    executeIntentMock.mockResolvedValue({
      status: 'NEED_CLARIFICATION', intentRecognized: false, intentCode: null, aiMode: 'READ',
      suggestedActions: ['效率分析报表', 'KPI指标报表'].map(actionName =>
        ({ actionCode: 'SELECT_INTENT', actionName })),
      ...signal,
    });
    const wrapper = await mountWithRole('factory_super_admin');
    await send(wrapper, '这周计划达成率多少');
    expect(executeIntentMock).toHaveBeenCalledOnce();
    expect(chatAnalysisStreamMock).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('auto-selects an upload after Java genuinely falls through on 全部数据', async () => {
    getUploadHistoryMock.mockResolvedValue({ success: true, data: [
      { id: 77, fileName: '工时.xlsx', status: 'COMPLETED', rowCount: 100 },
    ] });
    executeIntentMock.mockResolvedValue({ status: 'NO_MATCH', intentRecognized: false });
    const wrapper = await mountWithRole('factory_super_admin');
    const vm = wrapper.vm as unknown as AIQueryVm;
    expect(vm.selectedUploadId).toBe(0);
    vm.setAnalysisContext([{ unrelated: 9 }], []);

    const question = '各车间的实际工时是多少？';
    await send(wrapper, question);

    expect(executeIntentMock).toHaveBeenCalledOnce();
    expect(executeIntentMock).toHaveBeenCalledWith('F001', question, expect.objectContaining({ mode: 'READ' }));
    expect(chatAnalysisStreamMock).toHaveBeenCalledOnce();
    const [request] = chatAnalysisStreamMock.mock.calls[0] as unknown[];
    expect(request).toMatchObject({
      query: question,
      autoSelectUpload: true,
      uploadId: undefined,
      data: undefined,
    });
    expect(request).not.toHaveProperty('allowTenantDataFallback', false);
    wrapper.unmount();
  });

  it('问题 51: 咨询页载入数据后直接走上传分析(跳过 Java); 操作页仍走意图层 OPERATE', async () => {
    executeIntentMock.mockResolvedValue(successResponse);
    const wrapper = await mountWithRole('factory_super_admin');
    const vm = wrapper.vm as unknown as AIQueryVm;
    vm.setAnalysisContext([{ revenue: 120 }], []);
    await send(wrapper, '各产品的销售额占比是多少？');
    expect(executeIntentMock).not.toHaveBeenCalled();
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
    vm.activeAiTab = 'operate';
    await send(wrapper, '分析销售额的月度变化趋势，标注增长和下降的关键月份');
    expect(executeIntentMock).toHaveBeenCalledTimes(1);
    expect(executeIntentMock.mock.calls[0][2].mode).toBe('OPERATE');
    expect(chatAnalysisStreamMock).toHaveBeenCalledTimes(1);
    wrapper.unmount();
  });

  it('sends mode=READ on 咨询 tab and mode=OPERATE on 操作 tab with separate sessions', async () => {
    executeIntentMock.mockResolvedValue(successResponse);
    const wrapper = await mountWithRole('factory_super_admin');

    await send(wrapper, '查一下今天的库存');
    expect(executeIntentMock).toHaveBeenCalledTimes(1);
    expect(executeIntentMock.mock.calls[0][2].mode).toBe('READ');

    (wrapper.vm as unknown as AIQueryVm).activeAiTab = 'operate';
    await send(wrapper, '给五花肉入库 200kg');
    expect(executeIntentMock).toHaveBeenCalledTimes(2);
    expect(executeIntentMock.mock.calls[1][2].mode).toBe('OPERATE');

    // 独立 session: 操作 tab 不复用咨询会话
    const consultSession = executeIntentMock.mock.calls[0][2].sessionId;
    const operateSession = executeIntentMock.mock.calls[1][2].sessionId;
    expect(consultSession).toEqual(expect.any(String));
    expect(operateSession).toEqual(expect.any(String));
    expect(operateSession).not.toBe(consultSession);
  });

  it('renders the jump card on READ_MODE_WRITE_BLOCKED and resends on 操作 tab after click', async () => {
    executeIntentMock
      .mockResolvedValueOnce({
        ...successResponse,
        status: 'READ_MODE_WRITE_BLOCKED',
        aiMode: 'READ',
        message: '这是操作类请求，请切换到【操作】页处理。',
      })
      .mockResolvedValueOnce(successResponse);
    const wrapper = await mountWithRole('factory_super_admin');

    await send(wrapper, '给五花肉入库 200kg');
    expect(wrapper.find('.read-blocked-card').exists()).toBe(true);
    expect(wrapper.text()).toContain('这是操作类请求，请切换到【操作】页处理。');

    const jumpBtn = wrapper.findAll('button.el-button').find((b) => b.text().includes('前往操作页'));
    expect(jumpBtn).toBeTruthy();
    await jumpBtn!.trigger('click');
    await flushPromises();

    expect((wrapper.vm as unknown as AIQueryVm).activeAiTab).toBe('operate');
    expect(executeIntentMock).toHaveBeenCalledTimes(2);
    expect(executeIntentMock.mock.calls[1][1]).toBe('给五花肉入库 200kg');
    expect(executeIntentMock.mock.calls[1][2].mode).toBe('OPERATE');
  });

  it.each(['WEB_AI_OPERATE', null])('renders the structured notice and only offers the supplied destination (%s)', async destination => {
    executeIntentMock.mockResolvedValue({
      ...successResponse,
      status: 'READ_MODE_WRITE_BLOCKED',
      message: '当前入口只能查询，未执行写操作。',
      writeNotAllowed: { type: 'WRITE_NOT_ALLOWED_HERE', intentCode: 'PROCUREMENT_ORDER_CREATE', destination },
    });
    const wrapper = await mountWithRole('factory_super_admin');
    const question = '新建一张采购订单';
    await send(wrapper, question);

    const notice = wrapper.get('[data-testid="ai-read-only-write-notice"]');
    expect(notice.text()).toContain('当前入口只能查询，未执行写操作。');
    if (destination) {
      await notice.get('button').trigger('click');
      const vm = wrapper.vm as unknown as AIQueryVm;
      expect(vm.activeAiTab).toBe('operate');
      expect(vm.inputQuery).toBe(question);
    } else {
      expect(notice.find('button').exists()).toBe(false);
    }
    expect(executeIntentMock).toHaveBeenCalledTimes(1);
  });

  it('shows the read-only hint (no jump button) when the account has no write access', async () => {
    executeIntentMock.mockResolvedValue({
      ...successResponse,
      status: 'READ_MODE_WRITE_BLOCKED',
      message: '这是操作类请求，请切换到【操作】页处理。',
    });
    const wrapper = await mountWithRole('viewer');

    await send(wrapper, '给五花肉入库 200kg');
    expect(wrapper.find('.read-blocked-card').exists()).toBe(true);
    expect(wrapper.text()).toContain('您当前是只读账号，无法执行操作类请求');
    const jumpBtn = wrapper.findAll('button.el-button').find((b) => b.text().includes('前往操作页'));
    expect(jumpBtn).toBeUndefined();
  });

  it('auto re-sends previewOnly=true after WRITE_CONFIRM_REQUIRED on 操作 tab and renders the preview card', async () => {
    executeIntentMock
      .mockResolvedValueOnce({
        ...successResponse,
        status: 'WRITE_CONFIRM_REQUIRED',
        intentName: '原料入库',
        message: '该操作需要确认。',
      })
      .mockResolvedValueOnce({
        ...successResponse,
        status: 'PREVIEW',
        intentName: '原料入库',
        message: '{"material":"五花肉","quantity":"200kg"}',
        confirmableAction: {
          confirmToken: 'tok-123',
          commandDigest: 'digest-abc',
          expiresAt: '2026-07-24T00:05:00Z',
          expiresInSeconds: 300,
          description: '入库 五花肉 200kg',
          previewData: { material: '五花肉', quantity: '200kg', factoryId: 'F001' },
        },
      });
    const wrapper = await mountWithRole('factory_super_admin');
    (wrapper.vm as unknown as AIQueryVm).activeAiTab = 'operate';

    await send(wrapper, '给五花肉入库 200kg');

    expect(executeIntentMock).toHaveBeenCalledTimes(2);
    expect(executeIntentMock.mock.calls[1][2].previewOnly).toBe(true);
    expect(executeIntentMock.mock.calls[1][2].mode).toBe('OPERATE');
    // 同一 session 的续发 (slot-filling / token 绑定同会话)
    expect(executeIntentMock.mock.calls[1][2].sessionId)
      .toBe(executeIntentMock.mock.calls[0][2].sessionId);

    expect(wrapper.text()).toContain('原料入库 — 操作预览');
    expect(wrapper.text()).toContain('确认执行');
    expect(wrapper.text()).toContain('五花肉');
    // 内部键被隐藏
    expect(wrapper.text()).not.toContain('factoryId');
  });

  it.each([
    ['zh-CN', false, '操作预览生成失败，请重试。'],
    ['zh-CN', true, '操作预览生成失败，请稍后重试。'],
    ['it-IT', false, 'Impossibile generare l’anteprima dell’operazione. Riprova.'],
    ['it-IT', true, 'Impossibile generare l’anteprima dell’operazione. Riprova più tardi.'],
  ] as const)('localizes preview failure in %s (rejected=%s)', async (locale, reject, expected) => {
    setExplicitLocale(locale);
    executeIntentMock.mockResolvedValueOnce({ status: 'WRITE_CONFIRM_REQUIRED' });
    if (reject) executeIntentMock.mockRejectedValueOnce(new Error('offline'));
    else executeIntentMock.mockResolvedValueOnce({ status: 'UNKNOWN' });
    const wrapper = await mountWithRole('factory_super_admin');
    (wrapper.vm as unknown as AIQueryVm).activeAiTab = 'operate';
    await send(wrapper, 'Record a stock receipt');
    expect(executeIntentMock).toHaveBeenLastCalledWith('F001', 'Record a stock receipt',
      expect.objectContaining({ mode: 'OPERATE', previewOnly: true }));
    const text = wrapper.findAll('[data-testid="aiq-assistant-body"]').at(-1)!.text();
    expect(text).toContain(expected);
    if (locale === 'it-IT') expect(text).not.toMatch(/\p{Script=Han}/u);
    expect(confirmIntentActionMock).not.toHaveBeenCalled();
  });

  it('hides the tabs UI entirely for accounts without any write access', async () => {
    executeIntentMock.mockResolvedValue(successResponse);
    const viewerWrapper = await mountWithRole('viewer');
    expect(viewerWrapper.find('.ai-mode-tabs').exists()).toBe(false);
    // 只读账号仍走 READ 模式
    await send(viewerWrapper, '查一下今天的库存');
    expect(executeIntentMock.mock.calls[0][2].mode).toBe('READ');
  });

  it('shows the tabs UI for accounts with write access', async () => {
    const adminWrapper = await mountWithRole('factory_super_admin');
    expect(adminWrapper.find('.ai-mode-tabs').exists()).toBe(true);
  });
});
