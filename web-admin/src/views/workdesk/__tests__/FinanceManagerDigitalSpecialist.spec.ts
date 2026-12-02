import { reactive, defineComponent } from 'vue';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus, { ElMessage } from 'element-plus';
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

const { api, message } = vi.hoisted(() => ({
  api: { post: vi.fn(), get: vi.fn() },
  message: vi.fn(),
}));
const auth = reactive({ factoryId: 'F001', user: { id: 41 }, factoryName: '测试企业' });
let FinanceManagerWorkdesk: typeof import('../FinanceManagerWorkdesk.vue')['default'];
vi.mock('@/api/request', () => ({ default: api }));
vi.mock('element-plus', async importOriginal => ({
  ...await importOriginal<typeof import('element-plus')>(),
  ElMessage: message,
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }), useRoute: () => ({ query: {} }) }));

const FrameStub = defineComponent({ template: '<div data-frame><slot /></div>' });
const ConversationStub = defineComponent({ props: { response: String, error: String }, template: '<div data-conversation>{{ response }}{{ error }}<slot name="action" /></div>' });

function open() {
  return mount(FinanceManagerWorkdesk, {
    props: { digitalEmployee: true, employeeNavigationPending: true },
    global: { plugins: [ElementPlus], stubs: { DigitalEmployeeFrame: FrameStub, DigitalEmployeeConversation: ConversationStub } },
  });
}

describe('FinanceManager digital specialist', () => {
  it.each([undefined, 'INCOME_STATEMENT_QUERY'])('rejects generated financial prose without native facts (echo=%s)', async (intentCode) => {
    api.post.mockResolvedValue({ data: { status: 'SUCCESS', intentCode, formattedText: '不可信的全部为零', resultData: {} } });
    const wrapper = open(); await wrapper.setProps({ employeeNavigationPending: false }); await flushPromises();
    expect(wrapper.findComponent(ConversationStub).text()).not.toContain('不可信');
    expect(wrapper.text()).toContain('未收到可核验的利润表原始结果');
    wrapper.unmount();
  });
  it('renders the pure income tool facts and warnings rather than a contradictory generated empty-data summary', async () => {
    api.post.mockResolvedValue({ data: { status: 'SUCCESS', intentCode: 'INCOME_STATEMENT_QUERY', formattedText: '本月暂无利润表数据，各指标均为空', resultData: {
      message: '2026-11 利润表: 营业收入 ¥0.00 / 净利润 ¥-5.91',
      data: { startYear: 2026, startMonth: 11, endYear: 2026, endMonth: 11, netProfit: -5.91, metricWarnings: ['期间营业收入为零或缺失，毛利率不可计算'] },
    } } });
    const wrapper = open(); await wrapper.setProps({ employeeNavigationPending: false }); await flushPromises();
    const text = wrapper.findComponent(ConversationStub).text();
    expect(text).toContain('实际期间：2026-11 至 2026-11');
    expect(text).toContain('净利润 ¥-5.91');
    expect(text).toContain('毛利率不可计算');
    expect(text).not.toContain('各指标均为空');
    expect(wrapper.find('.metrics-grid').exists()).toBe(false);
    expect(api.post.mock.calls.every(([, body]) => body.intentCode !== 'MONTHLY_FINANCIAL_CLOSE')).toBe(true);
    wrapper.unmount();
  });
  beforeAll(async () => {
    FinanceManagerWorkdesk = (await import('../FinanceManagerWorkdesk.vue')).default;
  });
  beforeEach(() => {
    api.post.mockReset();
    api.get.mockReset();
    message.mockClear();
    api.post.mockResolvedValue({ data: { status: 'SUCCESS', formattedText: '本月经营摘要', resultData: { message: '本月经营摘要' } } });
    api.get.mockResolvedValue({ data: { items: [], count: 0 } });
    auth.factoryId = 'F001';
    auth.user = { id: 41 };
  });

  it('mounts in pending navigation without falling back to F006, then uses READ intent after identity is ready', async () => {
    const wrapper = open();
    await flushPromises();
    expect(api.post).not.toHaveBeenCalled();

    await wrapper.setProps({ employeeNavigationPending: false });
    await flushPromises();
    expect(api.post).toHaveBeenCalledWith('/F001/ai-intents/execute', expect.objectContaining({
      userInput: '查询本月利润表', mode: 'READ', intentCode: 'INCOME_STATEMENT_QUERY',
    }));
    expect(wrapper.find('[data-conversation]').exists()).toBe(true);
  });

  it('resets the previous identity and never reuses the old tenant path', async () => {
    const wrapper = open();
    await wrapper.setProps({ employeeNavigationPending: false });
    await flushPromises();
    api.post.mockClear();
    auth.factoryId = 'F002';
    await flushPromises();
    expect(api.post).toHaveBeenCalledWith('/F002/ai-intents/execute', expect.any(Object));
    expect(api.post.mock.calls.some(([path]) => String(path).includes('F006'))).toBe(false);
  });

  it('does not apply a delayed response from the previous identity', async () => {
    let resolveOld!: (value: unknown) => void;
    api.post.mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve; }));
    const wrapper = mount(FinanceManagerWorkdesk, {
      props: { digitalEmployee: true },
      global: { plugins: [ElementPlus], stubs: { DigitalEmployeeFrame: FrameStub, DigitalEmployeeConversation: ConversationStub } },
    });
    await flushPromises();
    auth.factoryId = 'F009';
    api.post.mockResolvedValueOnce({ data: { status: 'SUCCESS', formattedText: '新企业结果', resultData: { message: '新企业结果' } } });
    await flushPromises();
    resolveOld({ data: { status: 'SUCCESS', formattedText: '旧企业结果', resultData: {} } });
    await flushPromises();
    expect(wrapper.find('[data-conversation]').text()).toContain('新企业结果');
    expect(wrapper.find('[data-conversation]').text()).not.toContain('旧企业结果');
  });

  it('keeps the native approval flow separate from the READ specialist query', () => {
    const source = readFileSync(resolve(import.meta.dirname, '../FinanceManagerWorkdesk.vue'), 'utf8');
    expect(source).toContain('function submitApproval');
    expect(source).toContain('requestApprovalPreview');
    expect(source).toContain('confirmApprovalPreview');
  });

  // 生产形状：message 是整段预览 JSON 字符串，confirmableAction.description 是通用句，
  // previewData 外包一层 {success, data:{...}}，业务字段与具体说明在 data 里。
  const previewOf = (instanceId: string, action: string, text: string) => ({
    status: 'PREVIEW', message: '{"success":true,"data":{}}',
    confirmableAction: {
      confirmToken: 'tok-1', commandDigest: 'dig-1', expiresAt: '2099-01-01T00:00:00Z',
      description: '确认后将实际执行「审批执行」',
      previewData: { success: true, data: { status: 'PREVIEW', instanceId, action, message: text } },
    },
  });
  const PREVIEW_OK = previewOf('WF-1', 'APPROVE', '将批准采购订单 PO-1 的「财务审批」节点。');
  const CONFIRM_OK = { status: 'SUCCESS', message: '审批已提交', resultData: { instanceId: 'WF-1', action: 'APPROVE' } };

  const ITEM_1 = { instanceId: 'WF-1', moduleCode: 'PURCHASE', businessEntityId: 'PO-1', businessSummary: '测试采购单', currentNodeId: 'node-fin', currentNodeLabel: '财务审批' };
  const ITEM_2 = { instanceId: 'WF-2', moduleCode: 'PURCHASE', businessEntityId: 'PO-2', businessSummary: '第二张采购单', currentNodeId: 'node-fin', currentNodeLabel: '财务审批' };

  async function approveFlow(
    preview: Record<string, unknown> | (() => Promise<{ data: Record<string, unknown> }>),
    confirm: Record<string, unknown> | null,
    clicks = 2,
    opts: { items?: Record<string, unknown>[]; reject?: boolean; settle?: boolean } = {},
  ) {
    api.post.mockImplementation((path: string, body: Record<string, unknown>) => {
      if (path.endsWith('/ai-intents/confirm')) return Promise.resolve({ data: confirm });
      if (body.intentCode === 'APPROVAL_PENDING_QUERY') {
        return Promise.resolve({ data: {
          status: 'SUCCESS',
          resultData: { data: { count: (opts.items ?? [ITEM_1]).length, items: opts.items ?? [ITEM_1] } },
        } });
      }
      if (body.intentCode === 'APPROVAL_ACTION_EXECUTE') return typeof preview === 'function' ? preview() : Promise.resolve({ data: preview });
      return Promise.resolve({ data: { status: 'SUCCESS', formattedText: '月度摘要', resultData: {} } });
    });
    const wrapper = mount(FinanceManagerWorkdesk, {
      props: { digitalEmployee: false, employeeCanWrite: true },
      global: { plugins: [ElementPlus], stubs: { DigitalEmployeeFrame: FrameStub, DigitalEmployeeConversation: ConversationStub } },
    });
    await flushPromises();
    await wrapper.get(opts.reject ? '[data-testid="approval-reject-btn"]' : '[data-testid="approval-approve-btn"]').trigger('click');
    const vm = wrapper.vm as unknown as { approvalForm: { reasonOption: string } };
    vm.approvalForm.reasonOption = opts.reject ? '单据信息有误' : '审核无异常';
    await flushPromises();
    for (let i = 0; i < clicks; i += 1) {
      await wrapper.get('[data-testid="approval-submit-btn"]').trigger('click');
      await flushPromises();
      // confirmIntentAction 先 await crypto.subtle.digest（真异步，不在微任务队列里），
      // flushPromises 等不到；不等它落地，确认请求会晚到、被记进下一个用例的 mock 调用里。
      if (opts.settle !== false) {
        await vi.waitFor(() => expect((vm as unknown as { approvalSubmitting: boolean }).approvalSubmitting).toBe(false), { timeout: 20000 });
      }
    }
    const calls = api.post.mock.calls.filter(([path, body]) => path.endsWith('/ai-intents/confirm') || body.intentCode === 'APPROVAL_ACTION_EXECUTE');
    return { wrapper, calls, vm };
  }

  it('previews first and does not execute or confirm until the user clicks confirm', async () => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    const { wrapper, calls } = await approveFlow(PREVIEW_OK, CONFIRM_OK, 1);
    expect(calls).toHaveLength(1);
    expect(calls[0][0]).toBe('/F001/ai-intents/execute');
    expect(calls[0][1]).toMatchObject({
      intentCode: 'APPROVAL_ACTION_EXECUTE', previewOnly: true,
      context: { instanceId: 'WF-1', action: 'APPROVE', expectedNodeId: 'node-fin' },
    });
    expect(JSON.stringify(calls[0][1])).not.toContain('confirmed');
    expect(wrapper.find('[data-testid="approval-preview-panel"]').exists()).toBe(true);
    expect(ElMessage).not.toHaveBeenCalledWith(expect.objectContaining({ type: 'success' }));
    wrapper.unmount();
  });

  it('runs preview then confirm in order and shows success only on a matching SUCCESS echo', async () => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    const { wrapper, calls } = await approveFlow(PREVIEW_OK, CONFIRM_OK);
    expect(calls.map(([path]) => path)).toEqual(['/F001/ai-intents/execute', '/F001/ai-intents/confirm']);
    expect(calls[1][2]).toMatchObject({ headers: { 'X-Cretas-Confirmation-Token': 'tok-1' } });
    expect(calls[1][1]).toMatchObject({ commandDigest: 'dig-1', expiresAt: '2099-01-01T00:00:00Z' });
    expect(ElMessage).toHaveBeenLastCalledWith(expect.objectContaining({ type: 'success', message: expect.stringContaining('审批已提交') }));
    const pending = api.post.mock.calls.filter(([, body]) => body.intentCode === 'APPROVAL_PENDING_QUERY').length;
    expect(pending).toBe(2);
    wrapper.unmount();
  });

  it('shows the backend detail sentence (document and node) in the preview panel', async () => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    const { wrapper } = await approveFlow(PREVIEW_OK, CONFIRM_OK, 1);
    const panel = wrapper.get('[data-testid="approval-preview-panel"]').text();
    expect(panel).toContain('将批准采购订单 PO-1 的「财务审批」节点');
    expect(panel).not.toContain('确认后将实际执行');
    wrapper.unmount();
  });

  it('rejects a preview that echoes another document, and never reaches confirm', async () => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    const { wrapper, calls } = await approveFlow(previewOf('WF-OTHER', 'APPROVE', '别的单据'), CONFIRM_OK);
    expect(calls.filter(([path]) => path.endsWith('/ai-intents/confirm'))).toHaveLength(0);
    expect(wrapper.find('[data-testid="approval-preview-panel"]').exists()).toBe(false);
    expect(ElMessage).toHaveBeenLastCalledWith(expect.objectContaining({ type: 'error', message: expect.stringContaining('不一致') }));
    wrapper.unmount();
  });

  it('rejects a preview that echoes another action', async () => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    const { wrapper, calls } = await approveFlow(previewOf('WF-1', 'REJECT', '驳回'), CONFIRM_OK);
    expect(calls.filter(([path]) => path.endsWith('/ai-intents/confirm'))).toHaveLength(0);
    expect(ElMessage).toHaveBeenLastCalledWith(expect.objectContaining({ type: 'error', message: expect.stringContaining('不一致') }));
    wrapper.unmount();
  });

  it('REJECT also goes through preview then confirm', async () => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    const { wrapper, calls } = await approveFlow(
      previewOf('WF-1', 'REJECT', '将驳回采购订单 PO-1'),
      { status: 'SUCCESS', message: '已驳回', resultData: { instanceId: 'WF-1', action: 'REJECT' } },
      2, { reject: true });
    expect(calls.map(([path]) => path)).toEqual(['/F001/ai-intents/execute', '/F001/ai-intents/confirm']);
    expect(calls[0][1]).toMatchObject({ previewOnly: true, context: { instanceId: 'WF-1', action: 'REJECT', expectedNodeId: 'node-fin' } });
    expect(ElMessage).toHaveBeenLastCalledWith(expect.objectContaining({ type: 'success', message: expect.stringContaining('已驳回') }));
    wrapper.unmount();
  });

  it('refuses locally without any request when the pending item has no node id', async () => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    const { wrapper, calls } = await approveFlow(PREVIEW_OK, CONFIRM_OK, 1, { items: [{ ...ITEM_1, currentNodeId: undefined }] });
    expect(calls).toHaveLength(0);
    expect(ElMessage).toHaveBeenLastCalledWith(expect.objectContaining({ type: 'error', message: expect.stringContaining('缺少当前审批节点') }));
    wrapper.unmount();
  });

  it('drops a late preview of document A after the dialog was closed and reopened for document B', async () => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    let resolveA: (v: { data: Record<string, unknown> }) => void = () => {};
    const { wrapper, calls, vm } = await approveFlow(
      () => new Promise(resolve => { resolveA = resolve; }), CONFIRM_OK, 1, { items: [ITEM_1, ITEM_2], settle: false });
    expect(calls).toHaveLength(1);
    const state = vm as unknown as { approvalDialogVisible: boolean; approvalPreview: unknown };
    state.approvalDialogVisible = false;
    await flushPromises();
    await wrapper.findAll('[data-testid="approval-approve-btn"]')[1].trigger('click');
    await flushPromises();
    resolveA({ data: PREVIEW_OK });
    await flushPromises();
    expect(state.approvalPreview).toBeNull();
    expect(wrapper.find('[data-testid="approval-preview-panel"]').exists()).toBe(false);
    expect(api.post.mock.calls.filter(([path]) => path.endsWith('/ai-intents/confirm'))).toHaveLength(0);
    wrapper.unmount();
  });

  it.each([
    { name: 'preview refused', preview: { status: 'WRITE_CONFIRM_REQUIRED', message: '需要确认后才能执行' }, confirm: CONFIRM_OK, text: '需要确认后才能执行', confirmCalls: 0 },
    { name: 'preview unsupported', preview: { status: 'PREVIEW_UNSUPPORTED', message: '该工具不支持安全预览，未执行任何操作。' }, confirm: CONFIRM_OK, text: '未执行任何操作', confirmCalls: 0 },
    { name: 'confirm backend failure', preview: PREVIEW_OK, confirm: { status: 'FAILED', message: '节点已变化，请刷新' }, text: '节点已变化，请刷新', confirmCalls: 1 },
    { name: 'confirm WRITE_CONFIRM_REQUIRED', preview: PREVIEW_OK, confirm: { status: 'WRITE_CONFIRM_REQUIRED', message: '确认令牌已失效' }, text: '确认令牌已失效', confirmCalls: 1 },
    { name: 'confirm echo mismatch', preview: PREVIEW_OK, confirm: { status: 'SUCCESS', message: '审批已提交', resultData: { instanceId: 'WF-OTHER', action: 'APPROVE' } }, text: '未收到这张单据的审批结果', confirmCalls: 1 },
  ])('shows the real reason and no success for $name', async ({ preview, confirm, text, confirmCalls }) => {
    api.post.mockReset(); vi.mocked(ElMessage).mockClear();
    const { wrapper, calls } = await approveFlow(preview, confirm);
    expect(calls.filter(([path]) => path.endsWith('/ai-intents/confirm'))).toHaveLength(confirmCalls);
    expect(ElMessage).toHaveBeenLastCalledWith(expect.objectContaining({ type: 'error', message: expect.stringContaining(text), duration: 0 }));
    expect(ElMessage).not.toHaveBeenCalledWith(expect.objectContaining({ type: 'success' }));
    wrapper.unmount();
  });

  it('blocks approval handler when navigation is pending even with no write grant', async () => {
    const wrapper = mount(FinanceManagerWorkdesk, {
      props: { digitalEmployee: true, employeeCanWrite: false, employeeNavigationPending: false },
      global: { plugins: [ElementPlus], stubs: { DigitalEmployeeFrame: FrameStub, DigitalEmployeeConversation: ConversationStub } },
    });
    const vm = wrapper.vm as unknown as { approvalForm: { reasonOption: string; action: string }; approvalDialogTarget: Record<string, string> | null; submitApproval(): Promise<void> };
    vm.approvalDialogTarget = { instanceId: 'WF-OLD', moduleCode: 'PURCHASE', businessEntityId: 'PO-OLD', businessSummary: '旧单据' };
    vm.approvalForm.action = 'APPROVE';
    vm.approvalForm.reasonOption = '审核无异常';
    await vm.submitApproval();
    await wrapper.setProps({ employeeCanWrite: true, employeeNavigationPending: true });
    await vm.submitApproval();
    expect(api.post.mock.calls.some(([, body]) => body?.intentCode === 'APPROVAL_ACTION_EXECUTE')).toBe(false);
  });
});
