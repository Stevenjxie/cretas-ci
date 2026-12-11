import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, shallowMount } from '@vue/test-utils';
import { reactive } from 'vue';
import RecallPage from '../index.vue';
import { i18n, loadLocaleModule } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import {
  acknowledgeFactoryRecallShipment,
  closeFactoryRecall,
  createFactoryRecall,
  createFactoryRecallReturn,
  getFactoryRecall,
  getFactoryRecallFollowUp,
  listFactoryRecalls,
  previewFactoryRecall,
  type RecallTraceMatch,
} from '@/api/factoryRecall';

const routeState = reactive<{ query: Record<string, string> }>({ query: { batchId: '7' } });
const router = { push: vi.fn(), replace: vi.fn() };

vi.mock('@/api/factoryRecall', () => ({
  acknowledgeFactoryRecallShipment: vi.fn(),
  closeFactoryRecall: vi.fn(),
  createFactoryRecall: vi.fn(),
  createFactoryRecallReturn: vi.fn(),
  getFactoryRecall: vi.fn(),
  getFactoryRecallFollowUp: vi.fn(),
  listFactoryRecalls: vi.fn(),
  previewFactoryRecall: vi.fn(),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('vue-router', () => ({
  useRoute: () => routeState,
  useRouter: () => router,
}));

const preview = {
  batchId: 7,
  batchNumber: 'B-007',
  productName: '测试猪蹄',
  unit: 'kg',
  remainingInventory: 8,
  shipments: [
    {
      shipmentId: 'shipment-1',
      shipmentNumber: 'DLV-001',
      customerName: '测试客户',
      quantity: 5,
      unit: 'kg',
      returnedQuantity: 1,
      pendingReturnQuantity: 2,
      remainingReturnQuantity: 4,
      acknowledged: false,
      returnOrders: [{ id: 'return-1', returnNumber: 'RT-001', status: 'DRAFT', quantity: 1 }],
    },
  ],
};

const detail = {
  ...preview,
  id: 'recall-1',
  eventCode: 'RC-001',
  status: 'OPEN',
  reason: '产品质量异常',
  completedAt: null,
  canClose: false,
  blockers: [{ code: 'PENDING_RETURN', message: '还有 4 kg 退货未完成', shipmentId: 'shipment-1', quantity: 4 }],
};

const matchedTrace: RecallTraceMatch = {
  status: 'MATCHED',
  reason: null,
  remainingInventory: 0,
  unit: 'kg',
  finishedBatches: [{
    id: 'fg-1', batchNumber: 'B-007', productName: '测试猪蹄',
    basis: 'BATCH_NUMBER', reason: null, remainingInventory: 0, unit: 'kg',
    shipments: [{ shipmentId: 'shipment-1', shipmentNumber: 'DLV-001', customerName: '测试客户', quantity: 5, unit: 'kg' }],
  }],
};

const followUp = {
  recallId: 'recall-1',
  batchId: 7,
  batchNumber: 'B-007',
  unit: 'kg',
  recallCompleted: false,
  inventoryResolved: false,
  receivableResolved: false,
  completed: false,
  issues: [{ code: 'INVENTORY_PENDING', message: '仍有 2 kg 待处置' }],
  stock: [{
    finishedGoodsBatchId: 'fg-7', batchNumber: 'FG-007', origin: 'ORIGINAL', unit: 'kg',
    remainingQuantity: 2, disposalQuantity: 0, evidenceComplete: false, disposals: [],
  }],
  returns: [{
    returnOrderId: 'return-1', returnNumber: 'RT-001', status: 'DRAFT', quantity: 1,
    receivableStatus: 'PENDING', adjustments: [],
  }],
};

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((resolver) => { resolve = resolver; });
  return { promise, resolve };
}

beforeEach(async () => {
  await loadLocaleModule('quality');
  routeState.query = { batchId: '7' };
  vi.resetAllMocks();
  vi.mocked(previewFactoryRecall).mockResolvedValue(preview);
  vi.mocked(listFactoryRecalls).mockResolvedValue([detail]);
  vi.mocked(getFactoryRecall).mockResolvedValue(detail);
  vi.mocked(getFactoryRecallFollowUp).mockResolvedValue(followUp);
  vi.mocked(acknowledgeFactoryRecallShipment).mockResolvedValue(detail);
  vi.mocked(createFactoryRecallReturn).mockResolvedValue({ id: 'return-2', returnNumber: 'RT-002', status: 'DRAFT', quantity: 2 });
  vi.mocked(closeFactoryRecall).mockResolvedValue(detail);
});

async function openPage(extraStubs: Record<string, unknown> = {}) {
  const wrapper = shallowMount(RecallPage, {
    global: {
      plugins: [i18n],
      renderStubDefaultSlot: true,
      stubs: {
        'el-card': { template: '<section><slot name="header" /><slot /></section>' },
        'el-button': { props: { disabled: Boolean }, template: '<button :disabled="disabled"><slot /></button>' },
        'el-table': { template: '<div><slot /></div>' },
        'el-table-column': { template: '<div />' },
        ...extraStubs,
      },
    },
  });
  await flushPromises();
  return wrapper;
}

describe('quality recalls page', () => {
  it.each([
    ['en-US', 'Batch recalls', 'Refresh', 'View batch trace', 'Start a recall'],
    ['it-IT', 'Richiami dei lotti', 'Aggiorna', 'Visualizza la tracciabilità del lotto', 'Avvia un richiamo'],
  ] as const)('renders recall entry and trace navigation in %s', async (locale, title, refresh, trace, start) => {
    setExplicitLocale(locale);
    try {
      const wrapper = await openPage();
      expect(wrapper.text()).toContain(title);
      expect(wrapper.text()).toContain(refresh);
      expect(wrapper.text()).toContain(trace);
      expect(wrapper.text()).toContain(start);
      wrapper.unmount();
    } finally {
      setExplicitLocale('zh-CN');
    }
  });

  it('reloads the blocked preview in the selected language without enabling recall', async () => {
    vi.mocked(listFactoryRecalls).mockResolvedValue([]);
    const reasons = {
      'zh-CN': '没有可召回的出货记录',
      'en-US': 'There are no shipments eligible for recall',
      'it-IT': 'Non ci sono spedizioni richiamabili',
    };
    vi.mocked(previewFactoryRecall).mockImplementation(async () => ({
      ...preview,
      shipments: [],
      operationBlockedReasonCode: 'block.noShipment',
      operationBlockedReason: reasons[i18n.global.locale.value as keyof typeof reasons],
    }));
    const wrapper = await openPage();
    try {
      for (const [language, reason] of Object.entries(reasons)) {
        setExplicitLocale(language as keyof typeof reasons);
        await flushPromises();
        expect(wrapper.get('.blocker-alert').attributes('title')).toBe(reason);
        expect(wrapper.get('.start-card button[type="button"], .start-card button').attributes()).toHaveProperty('disabled');
      }
      expect(previewFactoryRecall).toHaveBeenCalledTimes(3);
      expect(createFactoryRecall).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
      setExplicitLocale('zh-CN');
    }
  });

  it('preserves a selected non-default recall and its pending return when the language changes', async () => {
    const selected = { ...detail, id: 'recall-2', canClose: true, blockers: [] };
    const written = {
      ...selected, canClose: false, blockers: detail.blockers, traceWarning: '范围待核实',
      shipments: [{ ...selected.shipments[0]!, remainingReturnQuantity: 2 }],
    };
    const post = deferred<Awaited<ReturnType<typeof createFactoryRecallReturn>>>();
    const readAfterPost = deferred<Awaited<ReturnType<typeof getFactoryRecall>>>();
    vi.mocked(listFactoryRecalls).mockResolvedValue([detail, selected]);
    vi.mocked(getFactoryRecallFollowUp).mockImplementation(async (_factory, id) => ({
      ...followUp, recallId: String(id),
    }));
    vi.mocked(getFactoryRecall).mockImplementation(async (_factory, id) =>
      String(id) === selected.id ? selected : detail);
    vi.mocked(createFactoryRecallReturn).mockReturnValue(post.promise);
    const wrapper = await openPage();
    const vm = wrapper.vm as unknown as {
      selectRecall: (row: typeof detail) => Promise<void>;
      openReturn: (shipment: typeof detail.shipments[number]) => void;
      submitReturn: () => Promise<void>;
      returnDialogVisible: boolean;
      returnQuantity: number;
      closeNote: string;
      selectedRecallId: string;
      detail: typeof detail;
    };
    try {
      await vm.selectRecall(selected);
      vm.closeNote = 'keep this note';
      vm.openReturn(selected.shipments[0]!);
      vm.returnQuantity = 2;
      const action = vm.submitReturn();
      const readsBeforeSwitch = vi.mocked(getFactoryRecall).mock.calls.length;
      setExplicitLocale('en-US');
      await flushPromises();
      expect(getFactoryRecall).toHaveBeenCalledTimes(readsBeforeSwitch);
      expect(vm.returnDialogVisible).toBe(true);
      expect(vm.returnQuantity).toBe(2);
      expect(vm.closeNote).toBe('keep this note');

      vi.mocked(getFactoryRecall).mockReturnValueOnce(readAfterPost.promise).mockResolvedValue(written);
      post.resolve({ id: 'return-2', returnNumber: 'RT-002', status: 'DRAFT', quantity: 2 });
      await flushPromises();
      expect(getFactoryRecall).toHaveBeenCalledTimes(readsBeforeSwitch + 1);
      setExplicitLocale('zh-CN');
      await flushPromises();
      readAfterPost.resolve({ ...written, traceWarning: 'Scope pending', blockers: [], canClose: true });
      await action;
      await flushPromises();
      expect(vm.selectedRecallId).toBe(selected.id);
      expect(vm.detail.shipments[0]?.remainingReturnQuantity).toBe(2);
      expect(vm.detail).toMatchObject({ canClose: false, blockers: detail.blockers, traceWarning: written.traceWarning });
      expect(vm.returnDialogVisible).toBe(false);
      expect(vm.closeNote).toBe('keep this note');
      expect(createFactoryRecallReturn).toHaveBeenCalledTimes(1);
    } finally {
      wrapper.unmount();
      setExplicitLocale('zh-CN');
    }
  });

  it('shows warehouse transfer scope, lot stock and shipments with distinct transfer statuses', async () => {
    vi.mocked(listFactoryRecalls).mockResolvedValue([]);
    vi.mocked(previewFactoryRecall).mockResolvedValue({
      ...preview,
      traceWarning: 'server fallback',
      trace: {
        ...matchedTrace, status: 'PARTIAL', remainingInventory: null, unit: null,
        transfer: {
          linkedDocuments: 3, possibleDocuments: 2, shippedWithoutChild: 1,
          receivedWithoutChild: 1, unresolvedDocuments: 0, cancelledDocuments: 1,
          rejectedDocuments: 1, reversedDocuments: 1, traversalLimited: false,
        },
        finishedBatches: [
          matchedTrace.finishedBatches[0]!,
          {
            id: 'fg-transfer', batchNumber: 'TRF-FG-007', productName: null, basis: 'TRANSFER_CHILD',
            transferNumber: 'MOVE-007', reason: null, remainingInventory: 4, unit: 'kg',
            shipments: [{ shipmentId: 'child', shipmentNumber: 'CHILD-DELIVERY', customerName: 'Child buyer', quantity: 3, unit: 'kg' }],
          },
        ],
      },
    });

    const wrapper = await openPage();
    const trace = wrapper.get('[data-testid="recall-trace"]');
    const warning = trace.get('[data-testid="recall-transfer-warning"]');
    expect(warning.attributes('title')).toContain('已记录 3 单同厂成品调拨，另有 2 单可能关联');
    expect(warning.attributes('description')).toContain('只记录首个来源批次');
    expect(trace.text()).toContain('已发运，未找到子批');
    expect(trace.text()).toContain('已收货，未找到子批');
    expect(trace.text()).toContain('已取消');
    expect(trace.text()).toContain('已拒绝');
    expect(trace.text()).toContain('已冲销（1 单），实物去向需核实');
    expect(trace.text()).toContain('调拨子批 · MOVE-007');
    expect(trace.text()).toContain('4 kg');
    expect(trace.text()).toContain('CHILD-DELIVERY · Child buyer');
    expect(trace.find('[data-testid="recall-trace-warning"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it('B528: a closed PARTIAL recall with linked finished lots says 部分追溯, not 没查到成品追溯结果', async () => {
    const partial: RecallTraceMatch = { ...matchedTrace, status: 'PARTIAL', reason: null };
    vi.mocked(listFactoryRecalls).mockResolvedValue([]);
    vi.mocked(previewFactoryRecall).mockResolvedValue({ ...detail, status: 'COMPLETED', trace: partial });
    const wrapper = await openPage({ 'el-alert': { template: '<div><slot name="title" /><slot /></div>' } });
    expect(wrapper.text()).toContain('部分追溯：已关联 1 个成品批');
    expect(wrapper.text()).not.toContain('没查到成品追溯结果');
    wrapper.unmount();
  });

  it('keeps the warning visible when reversal is the only transfer evidence', async () => {
    vi.mocked(listFactoryRecalls).mockResolvedValue([]);
    vi.mocked(previewFactoryRecall).mockResolvedValue({
      ...preview,
      trace: {
        ...matchedTrace, status: 'PARTIAL', remainingInventory: null, unit: null,
        transfer: {
          linkedDocuments: 0, possibleDocuments: 0, shippedWithoutChild: 0, receivedWithoutChild: 0,
          unresolvedDocuments: 0, cancelledDocuments: 0, rejectedDocuments: 0, reversedDocuments: 1, traversalLimited: false,
        },
        finishedBatches: [{
          ...matchedTrace.finishedBatches[0]!, basis: 'HISTORICAL_BATCH',
          remainingInventory: null, transferNumber: 'T-REVERSED',
        }],
      },
    });
    const wrapper = await openPage();
    const trace = wrapper.get('[data-testid="recall-trace"]');
    expect(trace.get('[data-testid="recall-transfer-warning"]').attributes('title')).toBe('已冲销（1 单），实物去向需核实');
    expect(trace.text()).toContain('历史出货批次 · T-REVERSED');
    wrapper.unmount();
  });

  it('shows unknown stock and shipment evidence even when the compatibility fields say zero', async () => {
    vi.mocked(listFactoryRecalls).mockResolvedValue([]);
    vi.mocked(previewFactoryRecall).mockResolvedValue({
      ...detail,
      remainingInventory: 0,
      shipments: [],
      trace: { status: 'UNMATCHED', reason: '没查到可确认归属的成品批', finishedBatches: [], remainingInventory: null, unit: null },
      operationBlockedReason: '没查到可确认归属的成品批，暂不能执行召回操作',
    });
    const wrapper = await openPage();
    const trace = wrapper.get('[data-testid="recall-trace"]');
    expect(trace.text()).toContain('剩余库存没查到 · 出货范围没查到');
    expect(trace.text()).not.toMatch(/库存\s*0|已发\s*0/);
    const button = wrapper.findAll('button').find(item => item.text() === '发起并隔离剩余成品');
    expect(button?.attributes()).toHaveProperty('disabled');
    await wrapper.get('.start-card el-form').trigger('submit');
    expect(createFactoryRecall).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('shows split finished lots, flags incomplete shipments and leaves supported operations available', async () => {
    vi.mocked(getFactoryRecall).mockResolvedValue({
      ...detail,
      canClose: true,
      traceWarning: '成品追溯范围与现有召回操作支持的同号成品范围不同',
      trace: {
        ...matchedTrace,
        remainingInventory: null,
        unit: null,
        finishedBatches: [
          matchedTrace.finishedBatches[0]!,
          {
            ...matchedTrace.finishedBatches[0]!, id: 'fg-2', batchNumber: 'FG-PLAN-007',
            basis: 'SHARED_LINEAGE', reason: '以下为整批数据', remainingInventory: 11, unit: '盒',
            shipmentCoverage: 'INCOMPLETE', shipmentReason: '出货范围不全',
            shipments: [{ shipmentId: 'ship-2', shipmentNumber: 'DLV-002', customerName: null, quantity: 3, unit: '箱' }],
          },
        ],
      },
    });
    const wrapper = await openPage();
    const trace = wrapper.get('[data-testid="recall-trace"]');
    expect(trace.text()).toContain('剩余库存 0 kg');
    expect(trace.text()).toContain('FG-PLAN-007');
    expect(trace.text()).toContain('剩余库存 11 盒');
    expect(trace.text()).toContain('已发 3 箱');
    expect(trace.text()).toContain('以下为整批数据');
    expect(trace.text()).toContain('出货范围不全');
    expect(trace.get('[data-testid="recall-trace-warning"]').attributes('title')).toContain('范围不同');
    for (const label of ['发起并隔离剩余成品', '确认结案', '记录客户联系', '登记实际退货']) {
      const button = wrapper.findAll('button').find(item => item.text() === label);
      expect(button).toBeDefined();
      expect(button?.attributes()).not.toHaveProperty('disabled');
    }
    wrapper.unmount();
  });

  it('keeps the start button enabled for a verified same-number lot', async () => {
    vi.mocked(listFactoryRecalls).mockResolvedValue([]);
    vi.mocked(previewFactoryRecall).mockResolvedValue({ ...detail, trace: matchedTrace });
    const wrapper = await openPage();
    expect(wrapper.get('[data-testid="recall-trace"]').text()).toContain('剩余库存 0 kg');
    expect(wrapper.findAll('button').find(item => item.text() === '发起并隔离剩余成品')?.attributes())
      .not.toHaveProperty('disabled');
    wrapper.unmount();
  });

  it('shows the frozen batch scope, selects a batch for returns and requires an incomplete-scope closure reason', async () => {
    const first = { ...detail.shipments[0]!, finishedBatchNumber: 'FG-FIRST', returnShipmentId: 'return-first' };
    const second = { ...first, finishedBatchNumber: 'FG-SECOND', returnShipmentId: 'return-second' };
    const scoped = {
      ...detail, scopeIncomplete: true, canClose: true, blockers: [], shipments: [first, second],
      scopedBatches: [{ id: 'fg-1', batchNumber: 'FG-FIRST', unit: 'kg' }, { id: 'fg-2', batchNumber: 'FG-SECOND', unit: 'kg' }],
    };
    vi.mocked(previewFactoryRecall).mockResolvedValue(scoped);
    vi.mocked(getFactoryRecall).mockResolvedValue(scoped);
    vi.mocked(closeFactoryRecall).mockResolvedValue({ ...scoped, status: 'COMPLETED' });

    const wrapper = await openPage();
    expect(wrapper.get('[data-testid="recall-scope-incomplete"]').attributes('title')).toContain('召回范围不全');
    expect(wrapper.get('[data-testid="recall-scoped-batches"]').text()).toContain('FG-FIRST、FG-SECOND');
    const previousLocale = i18n.global.locale.value;
    try {
      for (const locale of ['en-US', 'it-IT']) {
        i18n.global.locale.value = locale;
        await flushPromises();
        expect(wrapper.get('[data-testid="recall-scoped-batches"]').text()).toContain('FG-FIRST, FG-SECOND');
      }
    } finally {
      i18n.global.locale.value = previousLocale;
      await flushPromises();
    }
    expect(wrapper.findAll('.shipment-row')).toHaveLength(2);
    expect(wrapper.findAll('button').find(button => button.text() === '确认结案')?.attributes()).toHaveProperty('disabled');
    const vm = wrapper.vm as unknown as {
      openReturn: (shipment: typeof second) => void;
      returnQuantity: number;
      closeNote: string;
      submitReturn: () => Promise<void>;
      submitClose: () => Promise<void>;
    };
    vm.openReturn(second);
    vm.returnQuantity = 2;
    await vm.submitReturn();
    expect(createFactoryRecallReturn).toHaveBeenCalledWith('F006', 'recall-1', {
      shipmentId: 'return-second', quantity: 2, reason: '客户召回退货',
    });
    await vm.submitClose();
    expect(closeFactoryRecall).not.toHaveBeenCalled();
    vm.closeNote = '剩余去向待核实，已联系相关客户';
    await vm.submitClose();
    expect(closeFactoryRecall).toHaveBeenCalledWith('F006', 'recall-1', vm.closeNote || '剩余去向待核实，已联系相关客户');
    wrapper.unmount();
  });

  it('结案成功后事件列表与详情立即一致，不继续显示库存已隔离', async () => {
    vi.mocked(getFactoryRecall).mockResolvedValue({ ...detail, canClose: true });
    vi.mocked(closeFactoryRecall).mockResolvedValue({ ...detail, status: 'COMPLETED', canClose: true });
    const wrapper = await openPage();
    const vm = wrapper.vm as unknown as { submitClose: () => Promise<void>; detail: typeof detail; recalls: typeof detail[] };
    await vm.submitClose();
    expect(vm.detail.status).toBe('COMPLETED');
    expect(vm.recalls[0].status).toBe('COMPLETED');
    await vm.submitClose();
    expect(closeFactoryRecall).toHaveBeenCalledTimes(1);
    await flushPromises();
    const closeButton = wrapper.findAll('button').find(button => button.text() === '已结案');
    expect(closeButton?.attributes()).toHaveProperty('disabled');
    wrapper.unmount();
  });
  it('E-3: 批次扣留标签读召回事件的 eventCode，只认 FROZEN，不用检验单号字段', async () => {
    const wrapper = await openPage();
    const vm = wrapper.vm as unknown as { holdRecalls: (items: Array<Record<string, unknown>>) => Array<{ eventCode: string }> };
    expect(vm.holdRecalls([{ ...detail, status: 'FROZEN' }]).map((h) => h.eventCode)).toEqual(['RC-001']);
    expect(vm.holdRecalls([{ ...detail, status: 'OPEN' }, { ...detail, status: 'COMPLETED' }])).toEqual([]);
    expect(vm.holdRecalls([{ ...detail, status: 'FROZEN', eventCode: '' }])).toEqual([]);
    expect(JSON.stringify(vm.holdRecalls([{ ...detail, status: 'FROZEN' }]))).not.toContain('inspectionNo');
    wrapper.unmount();
  });
  it('loads the exact batch preview and recall list, then displays server batch context', async () => {
    const wrapper = await openPage();
    expect(previewFactoryRecall).toHaveBeenCalledWith('F006', 7);
    expect(listFactoryRecalls).toHaveBeenCalledWith('F006', 7);
    const state = wrapper.vm as unknown as { preview: typeof preview; recalls: typeof detail[]; detail: typeof detail | null };
    expect(state.preview).toMatchObject({ batchNumber: 'B-007', productName: '测试猪蹄' });
    expect(state.preview.shipments[0]).toMatchObject({ shipmentNumber: 'DLV-001', remainingReturnQuantity: 4 });
    expect(state.preview.shipments[0].returnOrders[0]).toMatchObject({ returnNumber: 'RT-001' });
    expect(state.recalls).toHaveLength(1);
    expect(getFactoryRecall).toHaveBeenCalledWith('F006', 'recall-1');
    expect(getFactoryRecallFollowUp).toHaveBeenCalledWith('F006', 'recall-1');
    expect(state.detail).toMatchObject({ id: 'recall-1', eventCode: 'RC-001' });
    expect((wrapper.vm as unknown as { followUp: typeof followUp }).followUp).toMatchObject({
      inventoryResolved: false,
      receivableResolved: false,
    });
    wrapper.unmount();
  });

  it('keeps follow-up errors visible instead of showing a false completed state', async () => {
    vi.mocked(getFactoryRecallFollowUp).mockRejectedValue(new Error('后续接口暂不可用'));
    const wrapper = await openPage();
    const state = wrapper.vm as unknown as { followUp: typeof followUp | null; followUpError: string };
    expect(state.followUp).toBeNull();
    expect(state.followUpError).toBe('后续接口暂不可用');
    wrapper.unmount();
  });

  it('keeps actual return boundaries and routes existing return details', async () => {
    const wrapper = await openPage();
    const vm = wrapper.vm as unknown as {
      openReturnOrder: (id: string) => void;
      returnShipment: { remainingReturnQuantity: number } | null;
      openReturn: (shipment: typeof preview.shipments[number]) => void;
    };
    vm.openReturnOrder('return-1');
    expect(router.push).toHaveBeenCalledWith({
      path: '/sales/returns/return-1',
      query: { recallId: 'recall-1', batchId: '7' },
    });
    vm.openReturn(preview.shipments[0]);
    expect(vm.returnShipment?.remainingReturnQuantity).toBe(4);
    wrapper.unmount();
  });

  it('routes follow-up disposal and receivable work with server-owned identifiers', async () => {
    const wrapper = await openPage();
    const vm = wrapper.vm as unknown as {
      openFollowUpDisposal: (stock: typeof followUp.stock[number], disposalId?: string) => void;
      openReceivable: (returnOrderId: string) => void;
    };
    vm.openFollowUpDisposal(followUp.stock[0], 'disposal-9');
    expect(router.push).toHaveBeenCalledWith({
      path: '/quality/disposals',
      query: { finishedGoodsBatchId: 'fg-7', recallId: 'recall-1', batchId: '7', disposalId: 'disposal-9' },
    });
    vm.openReceivable('return-1');
    expect(router.push).toHaveBeenCalledWith({ path: '/finance/ar-ap', query: { returnOrderId: 'return-1' } });
    wrapper.unmount();
  });

  it('reloads the current event detail when the cached batch page is activated again', async () => {
    const wrapper = await openPage();
    const refreshed = {
      ...detail,
      shipments: [{ ...detail.shipments[0], returnedQuantity: 3, remainingReturnQuantity: 2 }],
    };
    vi.mocked(getFactoryRecall).mockResolvedValue(refreshed);
    const vm = wrapper.vm as unknown as {
      loadBatchContext: (batchId: string) => Promise<void>;
      detail: typeof detail | null;
    };
    await vm.loadBatchContext('7');
    expect(vm.detail?.shipments[0]).toMatchObject({ returnedQuantity: 3, remainingReturnQuantity: 2 });
    wrapper.unmount();
  });

  it('keeps the newly selected batch/event when an earlier detail response arrives late', async () => {
    const wrapper = await openPage();
    const oldSummary = { ...detail, id: 'recall-old', batchId: 7 };
    const newSummary = { ...detail, id: 'recall-new', batchId: 8 };
    const oldDetail = deferred<typeof detail>();
    const newDetail = deferred<typeof detail>();
    const vm = wrapper.vm as unknown as {
      loadBatchContext: (batchId: string) => Promise<void>;
      selectRecall: (item: typeof detail) => Promise<void>;
      detail: (typeof detail) | null;
    };
    vi.mocked(previewFactoryRecall).mockResolvedValue({ ...preview, batchId: 8 });
    vi.mocked(listFactoryRecalls).mockResolvedValue([newSummary]);
    vi.mocked(getFactoryRecall).mockImplementation((_factoryId, id) =>
      String(id) === 'recall-old' ? oldDetail.promise : newDetail.promise,
    );

    const oldRequest = vm.selectRecall(oldSummary);
    await flushPromises();
    const newBatchRequest = vm.loadBatchContext('8');
    await flushPromises();
    newDetail.resolve({ ...detail, id: 'recall-new', batchId: 8 });
    await newBatchRequest;
    oldDetail.resolve({ ...detail, id: 'recall-old', batchId: 7 });
    await oldRequest;

    expect(vm.detail).toMatchObject({ id: 'recall-new', batchId: 8 });
    wrapper.unmount();
  });

  it('uses the server event actions and does not claim a return was received', async () => {
    vi.mocked(createFactoryRecall).mockResolvedValue(detail);
    const wrapper = await openPage();
    const vm = wrapper.vm as unknown as {
      detail: typeof detail;
      returnShipment: typeof preview.shipments[number] | null;
      returnQuantity: number | null;
      actionNotice: string;
      selectRecall: (item: typeof detail) => Promise<void>;
      submitReturn: () => Promise<void>;
    };
    await vm.selectRecall(detail);
    vm.returnShipment = preview.shipments[0];
    vm.returnQuantity = 2.1234;
    await vm.submitReturn();
    await flushPromises();
    expect(createFactoryRecallReturn).toHaveBeenCalledWith('F006', 'recall-1', {
      shipmentId: 'shipment-1', quantity: 2.1234, reason: '客户召回退货',
    });
    expect(vm.actionNotice).toBe('退货草稿已创建，请进入退货审批');
    expect(wrapper.text()).toContain('不代表已收货入库');
    expect(wrapper.text()).not.toContain('已收货入库成功');
    wrapper.unmount();
  });
});
