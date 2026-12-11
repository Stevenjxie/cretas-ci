import { flushPromises, mount, type VueWrapper } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { nextTick, reactive, ref } from 'vue';
import ElementPlus from 'element-plus';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import { ApiError } from '@/types/api';
import {
  individualDetail,
  mixedFarthestLayerTrace,
  noLabelTrace,
  noSectionsTrace,
  sixCattleTrace,
} from './fixtures';

/**
 * 溯源查询页 —— 行为验收 (真挂载、真渲染, 只桩掉 API / store / router)。
 *
 * ① 有祖先且全带个体 → 横幅「本批来自 6 头牛」
 * ② 最远层混一个不带个体的原料 → 不出横幅            ← 变异靶: 判据「全部」改「任一」
 * ③ traceCode: null → 「未打印标签」                    ← 变异靶: null 兜底改成显示批次号
 * ④ 批次不存在 (ApiError 404, 两种形状) → 「未找到批次 X」, ⛔ 不显示空表格
 * ⑤ 三个空数组 → 三张表不渲染 + 页尾一行「暂无加工/质检/出货记录」
 * 另: 来源链三态分开 / 可点的行打开个体抽屉 / `?batchNumber=` 带参直开。
 */

const routeMock = reactive<{ query: Record<string, string> }>({ query: {} });
const identity = reactive({ factoryId: 'F006', user: { id: 7 } });
const pushMock = vi.fn();
const replaceMock = vi.fn();
vi.mock('vue-router', () => ({
  useRoute: () => routeMock,
  useRouter: () => ({ push: pushMock, replace: replaceMock }),
}));

vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => identity,
}));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canAccess: () => true }) }));

vi.mock('@/api/request', () => ({ get: vi.fn(), post: vi.fn(), put: vi.fn(), del: vi.fn() }));

const getFullTraceMock = vi.fn();
const getRecentTraceabilityMock = vi.fn();
const findSalesOrdersForTraceMock = vi.fn();
const getPlansBySalesOrderMock = vi.fn();
const getBatchesForProductionPlansMock = vi.fn();
const getSalesOrderDocumentTraceMock = vi.fn();
const getHistoryMock = vi.fn();
const getEvidencePackMock = vi.fn();
const exportEvidencePackMock = vi.fn();
const getRecallImpactMock = vi.fn();
vi.mock('@/api/quality-disposition', () => ({ getDispositionHistory: (...args: unknown[]) => getHistoryMock(...args) }));
vi.mock('@/api/traceability', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/api/traceability')>()),
  getFullTrace: (...args: unknown[]) => getFullTraceMock(...args),
  getEvidencePack: (...args: unknown[]) => getEvidencePackMock(...args),
  exportEvidencePack: (...args: unknown[]) => exportEvidencePackMock(...args),
  getRecallImpact: (...args: unknown[]) => getRecallImpactMock(...args),
  getRecentTraceability: (...args: unknown[]) => getRecentTraceabilityMock(...args),
  findSalesOrdersForTrace: (...args: unknown[]) => findSalesOrdersForTraceMock(...args),
  getPlansBySalesOrder: (...args: unknown[]) => getPlansBySalesOrderMock(...args),
  getBatchesForProductionPlans: (...args: unknown[]) => getBatchesForProductionPlansMock(...args),
}));

const getDetailMock = vi.fn();
vi.mock('@/api/sourceIndividual', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/api/sourceIndividual')>()),
  getSourceIndividualDetail: (...args: unknown[]) => getDetailMock(...args),
}));
vi.mock('@/api/documentTrace', () => ({
  getSalesOrderDocumentTrace: (...args: unknown[]) => getSalesOrderDocumentTraceMock(...args),
}));

import TracePage from '../index.vue';
import IndividualDrawer from '../IndividualDrawer.vue';

function ok<T>(data: T) {
  return Promise.resolve({ success: true, data, message: '' });
}

const mounted: VueWrapper[] = [];
function mountPage() {
  const wrapper = mount(TracePage, { global: { plugins: [ElementPlus], stubs: { ...nuxtPilotStubs } } });
  mounted.push(wrapper);
  return wrapper;
}
afterEach(() => { mounted.splice(0).forEach(wrapper => wrapper.unmount()); });

async function search(wrapper: VueWrapper, batchNumber: string) {
  await wrapper.find('input[data-testid="batch-input"]').setValue(batchNumber);
  await wrapper.find('form.query-bar').trigger('submit');
  await flushPromises();
  await nextTick();
  await showListView(wrapper);
}

/** 追溯线默认是图; 本文件的断言针对分段列表, 查询后切到「列表」。图本身见 traceDagView.spec.ts。 */
async function showListView(wrapper: VueWrapper) {
  const radio = wrapper.find('[data-testid="trace-view-list"] input');
  if (radio.exists()) {
    await radio.setValue(true);
    await nextTick();
  }
}

beforeEach(() => {
  identity.factoryId = 'F006';
  identity.user.id = 7;
  routeMock.query = {};
  pushMock.mockReset();
  replaceMock.mockReset();
  getFullTraceMock.mockReset();
  getRecentTraceabilityMock.mockReset();
  findSalesOrdersForTraceMock.mockReset();
  getPlansBySalesOrderMock.mockReset();
  getBatchesForProductionPlansMock.mockReset();
  getSalesOrderDocumentTraceMock.mockReset();
  getDetailMock.mockReset();
  getHistoryMock.mockReset();
  getEvidencePackMock.mockReset();
  exportEvidencePackMock.mockReset();
  getRecallImpactMock.mockReset();
  getRecallImpactMock.mockRejectedValue(new Error('impact not stubbed'));
  getHistoryMock.mockResolvedValue([]);
  getRecentTraceabilityMock.mockResolvedValue({ success: true, data: { content: [], totalElements: 0, totalPages: 0, size: 20, number: 0 } });
  getSalesOrderDocumentTraceMock.mockResolvedValue({ success: true, data: { anchorType: 'SALES_ORDER', anchorId: 'SO-1', anchorNumber: 'SO-1', documents: [], missingLinks: [] } });
});

describe('溯源查询页 — 「本批来自 N 头牛」横幅', () => {
  it('explains shared group inputs and links to the actual owner without inventing direct lineage', async () => {
    const trace = noSectionsTrace();
    trace.lineage = { rootType: 'PRODUCTION_BATCH', rootId: '32', ancestors: [], maxDepth: 0, nodeCount: 1 };
    trace.sharedInputSourceBatchNumber = 'PB-SHARED-OWNER';
    trace.materials = [{ batchNumber: 'RAW-GROUP-1', materialName: '同组原料', materialType: '肉类',
      supplierName: '供应商', receiptDate: '2026-10-19', quantity: 1, unit: 'kg', status: 'USED_UP' }];
    getFullTraceMock.mockResolvedValue({ success: true, data: trace });
    const wrapper = mountPage();
    await search(wrapper, 'PB-CO-PRODUCT');
    expect(wrapper.get('[data-testid="shared-input-notice"]').text()).toContain('不代表本产品单独耗用');
    expect(wrapper.get('[data-testid="materials-table"]').text()).toContain('同组投入量');
    expect(wrapper.get('[data-testid="materials-table"]').text()).toContain('RAW-GROUP-1');
    expect(wrapper.find('[data-testid="lineage-empty"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="lineage-timeline"]').exists()).toBe(false);
    await wrapper.get('[data-testid="shared-input-source-link"]').trigger('click');
    expect(pushMock).toHaveBeenCalledWith({ path: '/production/traceability', query: { batchNumber: 'PB-SHARED-OWNER' } });
  });

  it('keeps a batch without shared input proof in its original empty-source state', async () => {
    const trace = noSectionsTrace();
    trace.lineage = { rootType: 'PRODUCTION_BATCH', rootId: '32', ancestors: [], maxDepth: 0, nodeCount: 1 };
    getFullTraceMock.mockResolvedValue({ success: true, data: trace });
    const wrapper = mountPage();
    await search(wrapper, 'PB-NO-SOURCE');
    expect(wrapper.find('[data-testid="shared-input-notice"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="shared-input-source-link"]').exists()).toBe(false);
    expect(wrapper.get('[data-testid="lineage-empty"]').text()).toContain('无上游血缘记录');
  });

  it('keeps the latest SKU query when an older response arrives last', async () => {
    let resolveOld!: (value: { success: boolean; data: ReturnType<typeof sixCattleTrace> }) => void;
    getFullTraceMock.mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve; }));
    const wrapper = mountPage();
    await wrapper.find('input[data-testid="batch-input"]').setValue('PB-OLD');
    await wrapper.find('form.query-bar').trigger('submit');
    const latest = sixCattleTrace();
    latest.production.batchNumber = 'PB-NEW';
    latest.production.productName = '盒装新品';
    getFullTraceMock.mockResolvedValueOnce({ success: true, data: latest });
    await search(wrapper, 'PB-NEW');
    resolveOld({ success: true, data: sixCattleTrace() });
    await flushPromises();
    expect(wrapper.get('[data-testid="production-card"]').text()).toContain('盒装新品');
    expect(wrapper.get('[data-testid="production-card"]').text()).toContain('PB-NEW');
  });

  it('reloads a new batch deep link in the same mounted page', async () => {
    getFullTraceMock.mockResolvedValue({ success: true, data: sixCattleTrace() });
    const wrapper = mountPage();
    routeMock.query = { batchNumber: 'PB-NEXT' };
    await flushPromises();
    expect(getFullTraceMock).toHaveBeenLastCalledWith('F006', 'PB-NEXT');
    expect((wrapper.get('input[data-testid="batch-input"]').element as HTMLInputElement).value).toBe('PB-NEXT');
  });

  it.each(['factory', 'reviewer'])('ignores an in-flight response after the %s changes', async changed => {
    let resolveOld!: (value: { success: boolean; data: ReturnType<typeof sixCattleTrace> }) => void;
    getFullTraceMock.mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve; }));
    const wrapper = mountPage();
    await wrapper.find('input[data-testid="batch-input"]').setValue('PB-OLD');
    await wrapper.find('form.query-bar').trigger('submit');
    if (changed === 'factory') identity.factoryId = 'F-OTHER';
    else identity.user.id = 8;
    await nextTick();
    resolveOld({ success: true, data: sixCattleTrace() });
    await flushPromises();
    expect(wrapper.find('[data-testid="production-card"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="trace-idle"]').exists()).toBe(true);
  });

  it('rejects a response belonging to another factory and offers no detail link', async () => {
    const data = sixCattleTrace();
    data.production.factoryId = 'F-OTHER';
    data.production.batchId = 8;
    getFullTraceMock.mockResolvedValue({ success: true, data });
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    expect(wrapper.get('[data-testid="trace-error"]').text()).toContain('当前工厂不一致');
    expect(wrapper.find('[data-testid="batch-evidence-link"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="production-card"]').exists()).toBe(false);
  });

  it('does not fabricate a production link for legacy traces without a numeric batch id', async () => {
    getFullTraceMock.mockResolvedValue({ success: true, data: sixCattleTrace() });
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    expect(wrapper.find('[data-testid="production-card"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="batch-evidence-link"]').exists()).toBe(false);
  });

  it('uses the returned numeric batch id for the existing input-output and cost page', async () => {
    const data = sixCattleTrace();
    data.production.batchId = 8;
    getFullTraceMock.mockResolvedValue({ success: true, data });
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    await wrapper.get('[data-testid="batch-evidence-link"]').trigger('click');
    expect(pushMock).toHaveBeenCalledWith({ path: '/production/batches/8' });
  });

  it('① 六头牛全带个体 ⇒ 横幅「本批来自 6 头牛」', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(getFullTraceMock).toHaveBeenCalledWith('F006', 'PB-2026-001');
    const banner = wrapper.find('[data-testid="source-individual-banner"]');
    expect(banner.exists()).toBe(true);
    expect(banner.text()).toBe('本批来自 6 头牛');
    // 阳性对照: 六个个体行都渲染了、且都可点 (后端给了 id)
    expect(wrapper.findAll('[data-testid="lineage-individual"]')).toHaveLength(6);
    expect(wrapper.findAll('[data-testid="lineage-chevron"]')).toHaveLength(6);
  });

  it('② 最远层混一袋盐 ⇒ 不出横幅 (count=5 仍 >0, 只有「全部」这个条件不满足)', async () => {
    getFullTraceMock.mockImplementation(() => ok(mixedFarthestLayerTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    // 阳性对照: 链本身画出来了 (两层、六行), 否则「没横幅」可能只是页面没渲染
    expect(wrapper.find('[data-testid="lineage-timeline"]').exists()).toBe(true);
    expect(wrapper.findAll('[data-testid="lineage-node"]')).toHaveLength(6);
    expect(wrapper.findAll('[data-testid="lineage-individual"]')).toHaveLength(5);
    expect(wrapper.text()).toContain('食盐');

    expect(wrapper.find('[data-testid="source-individual-banner"]').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('本批来自');
  });
});

describe('溯源查询页 — 最近批次与销售单入口', () => {
  it('loads recent batches from the traceability list and queries the selected real batch', async () => {
    getRecentTraceabilityMock.mockResolvedValue({ success: true, data: {
      content: [{ batchNumber: 'PB-RECENT', productName: '冷鲜牛腩', productionDate: '2026-11-05', qualityStatus: 'PASSED', status: 'COMPLETED', completedQuantity: 18 }],
      totalElements: 1, totalPages: 1, size: 20, number: 0,
    } });
    getFullTraceMock.mockResolvedValue({ success: true, data: sixCattleTrace() });
    const wrapper = mountPage();
    await flushPromises();
    expect(wrapper.get('[data-testid="recent-batches-table"]').text()).toContain('PB-RECENT');
    await wrapper.get('[data-testid="recent-batch-query"]').trigger('click');
    await flushPromises();
    expect(getFullTraceMock).toHaveBeenCalledWith('F006', 'PB-RECENT');
  });

  it('resolves sales order by ID → plan ID → productionPlanId, never by display fields', async () => {
    findSalesOrdersForTraceMock.mockResolvedValue([{ id: 'SO-1', orderNumber: 'SO-2026-001' }]);
    getPlansBySalesOrderMock.mockResolvedValue([{ id: 'PLAN-1', planNumber: 'PLAN-2026-001', sourceOrderId: 'SO-1' }]);
    getBatchesForProductionPlansMock.mockResolvedValue([{ id: 'BATCH-ID-1', batchNumber: 'PB-2026-001', productionPlanId: 'PLAN-1' }]);
    getSalesOrderDocumentTraceMock.mockResolvedValue({ success: true, data: {
      anchorType: 'SALES_ORDER', anchorId: 'SO-1', anchorNumber: 'SO-2026-001', missingLinks: [],
      documents: [
        { documentType: 'PURCHASE_ORDER', documentId: 'PO-1', documentNumber: 'PO-2026-001', direction: 'UPSTREAM' },
        { documentType: 'PURCHASE_RECEIPT', documentId: 'RCV-1', documentNumber: 'RCV-2026-001', direction: 'UPSTREAM' },
      ],
    } });
    getFullTraceMock.mockResolvedValue({ success: true, data: sixCattleTrace() });
    const wrapper = mountPage();
    await wrapper.get('[data-testid="mode-sales-order"]').trigger('click');
    await wrapper.get('[data-testid="sales-order-input"]').setValue('SO-2026-001');
    await wrapper.find('[data-testid="sales-order-trace"] form').trigger('submit');
    await flushPromises();
    expect(findSalesOrdersForTraceMock).toHaveBeenCalledWith('F006', 'SO-2026-001');
    expect(getPlansBySalesOrderMock).toHaveBeenCalledWith('F006', 'SO-1');
    expect(getBatchesForProductionPlansMock).toHaveBeenCalledWith('F006', ['PLAN-1']);
    expect(getSalesOrderDocumentTraceMock).toHaveBeenCalledWith('F006', 'SO-1');
    expect(wrapper.get('[data-testid="sales-source-documents"]').text()).toContain('PO-2026-001');
    expect(wrapper.get('[data-testid="sales-source-documents"]').text()).toContain('RCV-2026-001');
    await wrapper.findAll('[data-testid="sales-source-document"]')[0].trigger('click');
    expect(pushMock).toHaveBeenCalledWith({ path: '/procurement/orders/PO-1' });
    await wrapper.get('[data-testid="sales-batch-option"]').trigger('click');
    await flushPromises();
    expect(getFullTraceMock).toHaveBeenCalledWith('F006', 'PB-2026-001');
    expect(wrapper.get('[data-testid="trace-sales-anchor"]').text()).toContain('SO-2026-001');
    expect(wrapper.get('[data-testid="trace-document-anchors"]').text()).toContain('SH-2026-001');
  });

  it('keeps four-state failure and empty semantics for recent batches and sales lookup', async () => {
    getRecentTraceabilityMock.mockRejectedValue(new Error('最近批次服务不可用'));
    findSalesOrdersForTraceMock.mockResolvedValue([]);
    const wrapper = mountPage();
    await flushPromises();
    expect(wrapper.get('[data-testid="recent-batches-error"]').text()).toContain('最近批次服务不可用');
    await wrapper.get('[data-testid="mode-sales-order"]').trigger('click');
    await wrapper.get('[data-testid="sales-order-input"]').setValue('SO-NONE');
    await wrapper.find('[data-testid="sales-order-trace"] form').trigger('submit');
    await flushPromises();
    expect(wrapper.get('[data-testid="sales-order-empty"]').exists()).toBe(true);
  });

  it('does not let an old recent-batch response cross a tenant or actor change', async () => {
    let resolveOld!: (value: unknown) => void;
    getRecentTraceabilityMock.mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve; }));
    const wrapper = mountPage();
    identity.factoryId = 'F007';
    identity.user.id = 8;
    await nextTick();
    resolveOld({ success: true, data: { content: [{ batchNumber: 'OLD-TENANT', productName: '旧租户', productionDate: '2026-11-05', qualityStatus: 'PASS', status: 'COMPLETED', completedQuantity: 1 }], totalElements: 1, totalPages: 1, size: 20, number: 0 } });
    await flushPromises();
    expect(wrapper.find('[data-testid="recent-batches-table"]').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('OLD-TENANT');
  });
});

describe('溯源查询页 — 溯源码卡', () => {
  it('追溯线默认是图; 切到「列表」才出分段列表, 切回图又收起', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    const wrapper = mountPage();
    await wrapper.find('input[data-testid="batch-input"]').setValue('PB-2026-001');
    await wrapper.find('form.query-bar').trigger('submit');
    await flushPromises();
    expect(wrapper.find('[data-testid="trace-dag"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="lineage-card"]').exists()).toBe(false);
    await wrapper.find('[data-testid="trace-view-list"] input').setValue(true);
    expect(wrapper.find('[data-testid="trace-dag"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="lineage-card"]').exists()).toBe(true);
    await wrapper.find('[data-testid="trace-view-graph"] input').setValue(true);
    expect(wrapper.find('[data-testid="trace-dag"]').exists()).toBe(true);
  });
  it('③ traceCode: null ⇒ 「未打印标签」, ⛔ 不拿批次号顶到溯源码的位置', async () => {
    getFullTraceMock.mockImplementation(() => ok(noLabelTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    const missing = wrapper.find('[data-testid="trace-code-missing"]');
    expect(missing.exists()).toBe(true);
    expect(missing.text()).toBe('未打印标签');
    expect(wrapper.find('[data-testid="trace-code"]').exists()).toBe(false);
    // 批次号仍在卡上, 但在它自己的那一行, 不冒充溯源码
    expect(wrapper.find('[data-testid="trace-code-batch"]').text()).toContain('PB-2026-001');
  });

  it('阴性对照: 有 traceCode 时显示它, 「未打印标签」不出现', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(wrapper.find('[data-testid="trace-code"]').text()).toBe('TC-PB-2026-001');
    expect(wrapper.find('[data-testid="trace-code-missing"]').exists()).toBe(false);
  });
});

describe('溯源查询页 — 批次不存在', () => {
  it.each([
    // 后端真实形状: HTTP 200 + {success:false, code:404} → 拦截器给 ApiError(code=404, status=undefined)
    ['200+success:false', new ApiError('未找到该批次信息', 404 as unknown as string)],
    // 真 HTTP 404
    ['HTTP 404', new ApiError('请求的接口不存在', 'NOT_FOUND', 404)],
  ])('④ %s ⇒ 「未找到批次 X」, 不显示空表格', async (_shape, error) => {
    getFullTraceMock.mockImplementation(() => Promise.reject(error));
    const wrapper = mountPage();
    await search(wrapper, 'PB-NOPE');

    const notFound = wrapper.find('[data-testid="trace-not-found"]');
    expect(notFound.exists()).toBe(true);
    expect(notFound.text()).toContain('未找到批次 PB-NOPE');
    expect(wrapper.find('[data-testid="production-card"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="lineage-card"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="trace-error"]').exists()).toBe(false);
  });

  it('阴性对照: 403 不是「未找到」—— 显示错误原话, 不说批次不存在', async () => {
    getFullTraceMock.mockImplementation(() => Promise.reject(new ApiError('权限不足', 'FORBIDDEN', 403)));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(wrapper.find('[data-testid="trace-not-found"]').exists()).toBe(false);
    const err = wrapper.find('[data-testid="trace-error"]');
    expect(err.exists()).toBe(true);
    expect(err.text()).toContain('权限不足');
  });
});

describe('溯源查询页 — 加工 / 质检 / 出货', () => {
  it('区分跨午夜实际出货时间与计划交付日，不把计划日当成实际出货', async () => {
    const trace = sixCattleTrace();
    trace.shipments = [{ shipmentNumber: 'DLV-CROSS-DAY', shipmentDate: '2026-10-17',
      shippedAt: '2026-10-17T00:00:21', plannedDeliveryDate: '2026-10-16', shipmentTimeSource: 'LINEAGE_EVENT',
      customerName: '体验客户', quantity: 10, unit: '盒', status: 'SHIPPED' }];
    getFullTraceMock.mockImplementation(() => ok(trace));
    const wrapper = mountPage(); await search(wrapper, 'PB-CROSS-DAY');
    const shipping = wrapper.get('[data-testid="shipment-table"]').text();
    expect(shipping).toContain('实际出货时间');
    expect(shipping).toContain('计划交付日期');
    expect(shipping).toContain('2026-10-17 00:00:21');
    expect(shipping).toContain('2026-10-16');
  });

  it('没有实际出货流水时明确未留存，历史记录只显示已有日期精度', async () => {
    const trace = sixCattleTrace();
    trace.shipments = [{ shipmentNumber: 'DLV-NO-TIME', shipmentDate: null,
      shippedAt: null, plannedDeliveryDate: '2026-10-16', shipmentTimeSource: 'UNRECORDED',
      customerName: '体验客户', quantity: 10, unit: '盒', status: 'SHIPPED' },
      { shipmentNumber: 'LEGACY', shipmentDate: '2026-10-15', shipmentTimeSource: 'LEGACY_DATE_ONLY',
        customerName: '体验客户', quantity: 1, unit: 'kg', status: 'SHIPPED' }];
    getFullTraceMock.mockImplementation(() => ok(trace));
    const wrapper = mountPage(); await search(wrapper, 'PB-NO-TIME');
    const shipping = wrapper.get('[data-testid="shipment-table"]').text();
    expect(shipping).toContain('未留存实际时间');
    expect(shipping).toContain('2026-10-15（仅日期）');
  });

  it('盒装产出保留盒，实际出货表显示本批次的已发数量', async () => {
    const trace = sixCattleTrace();
    trace.processingStages = [{ stageType: 'PROCESS_SHEET', stageName: '熟制包装', stageOrder: 1,
      inputWeight: 10, outputWeight: 20, inputUnit: 'kg', outputUnit: '盒' }];
    trace.shipments = [{ shipmentNumber: 'DLV-P0-01', shipmentDate: '2026-10-16',
      customerName: '本地体验客户', quantity: 10, unit: '盒', status: 'SHIPPED' }];
    getFullTraceMock.mockImplementation(() => ok(trace));
    const wrapper = mountPage();
    await search(wrapper, 'PB-P0-BOX');
    const process = wrapper.find('[data-testid="processing-table"]');
    expect(process.text()).toContain('10 kg → 20 盒');
    expect(process.text()).not.toContain('20kg');
    const shipping = wrapper.find('[data-testid="shipment-table"]');
    expect(shipping.text()).toContain('DLV-P0-01');
    expect(shipping.text()).toContain('本地体验客户');
    expect(shipping.text()).toContain('10 盒');
    expect(wrapper.find('[data-testid="empty-sections-line"]').exists()).toBe(false);
  });

  it('逐道单位缺失时明确未记录，不猜公斤；存量重量记录仍按公斤显示', async () => {
    const trace = sixCattleTrace();
    trace.processingStages = [{ stageType: 'PROCESS_SHEET', stageName: '未记单位', stageOrder: 1,
      inputWeight: 10, outputWeight: 20 }, { stageType: 'CUTTING', stageName: '历史重量工序', stageOrder: 2,
      inputWeight: 5, outputWeight: 4 }];
    getFullTraceMock.mockImplementation(() => ok(trace));
    const wrapper = mountPage();
    await search(wrapper, 'PB-P0-UNKNOWN');
    const process = wrapper.find('[data-testid="processing-table"]').text();
    expect(process).toContain('10 （单位未记录） → 20 （单位未记录）');
    expect(process).toContain('5 kg → 4 kg');
  });
  it('⑤ 三个空数组 ⇒ 三张表都不渲染, 页尾一行「暂无加工/质检/出货记录」', async () => {
    getFullTraceMock.mockImplementation(() => ok(noSectionsTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(wrapper.find('[data-testid="processing-table"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="quality-table"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="shipment-table"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="empty-sections-line"]').text()).toBe('暂无加工/质检/出货记录');
  });

  it('阴性对照: 三段都有内容 ⇒ 三张表都在, 页尾那一行不出现', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(wrapper.find('[data-testid="processing-table"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="quality-table"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="shipment-table"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="empty-sections-line"]').exists()).toBe(false);
    // 表格真的渲染了行, 不只是壳
    expect(wrapper.text()).toContain('分割');
    expect(wrapper.text()).toContain('SH-2026-001');
  });

  it('只有一段空 ⇒ 页尾只列那一段', async () => {
    getFullTraceMock.mockImplementation(() => ok({ ...sixCattleTrace(), shipments: [] }));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(wrapper.find('[data-testid="empty-sections-line"]').text()).toBe('暂无出货记录');
  });
});

describe('溯源查询页 — 来源链三态', () => {
  it('上游数量只统计祖先，不把成品和出货后代算成上游', async () => {
    const trace = sixCattleTrace();
    trace.lineage = { ...trace.lineage!, ancestors: [{ depth: 1, nodes: trace.lineage!.ancestors[0].nodes.slice(0, 2) }], nodeCount: 99 };
    getFullTraceMock.mockImplementation(() => ok(trace));
    const wrapper = mountPage();
    await search(wrapper, 'PB-P0-COUNT');
    expect(wrapper.find('[data-testid="lineage-card"]').text()).toContain('2 个上游节点');
    expect(wrapper.find('[data-testid="lineage-card"]').text()).not.toContain('99 个上游节点');
  });
  it('lineage 为 null ⇒ 「来源链暂时取不到」(本次没拿到, 不是没有上游)', async () => {
    getFullTraceMock.mockImplementation(() => ok({ ...sixCattleTrace(), lineage: null }));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(wrapper.find('[data-testid="lineage-unavailable"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="lineage-empty"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="source-individual-banner"]').exists()).toBe(false);
  });

  it('ancestors 为空 ⇒ 「无上游血缘记录」', async () => {
    const t = sixCattleTrace();
    t.lineage = { ...t.lineage!, ancestors: [], nodeCount: 0, sourceIndividualCount: 0 };
    getFullTraceMock.mockImplementation(() => ok(t));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(wrapper.find('[data-testid="lineage-empty"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="lineage-unavailable"]').exists()).toBe(false);
  });

  it('两层按 depth 从远到近排, 标签「上游第 2 层」在「直接上游」上面', async () => {
    getFullTraceMock.mockImplementation(() => ok(mixedFarthestLayerTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    const labels = wrapper.findAll('.el-timeline-item__timestamp').map((el) => el.text());
    expect(labels).toEqual(['上游第 2 层', '直接上游']);
  });
});

describe('溯源查询页 — 个体抽屉', () => {
  it('换工厂后迟到的个体档案响应不会覆盖新工厂', async () => {
    const oldDetail = individualDetail();
    const newDetail = {
      ...oldDetail,
      individual: { ...oldDetail.individual, id: 'si-new', individualCode: 'NEW-FACTORY-001' },
    };
    const oldResponse = await ok(oldDetail);
    let resolveOld!: (res: typeof oldResponse) => void;
    getDetailMock
      .mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve; }))
      .mockImplementationOnce(() => ok(newDetail));
    const drawer = mount(IndividualDrawer, {
      global: { plugins: [ElementPlus], stubs: { ...nuxtPilotStubs } },
      props: { modelValue: false, factoryId: 'F006', individualId: oldDetail.individual.id },
    });
    mounted.push(drawer);
    await drawer.setProps({ modelValue: true });
    await flushPromises();

    await drawer.setProps({ factoryId: 'F007', individualId: 'si-new' });
    await flushPromises();
    expect(getDetailMock).toHaveBeenLastCalledWith('F007', 'si-new');
    expect(drawer.get('[data-testid="drawer-title"]').text()).toBe('NEW-FACTORY-001');

    resolveOld(oldResponse);
    await flushPromises();
    expect(drawer.get('[data-testid="drawer-title"]').text()).toBe('NEW-FACTORY-001');
  });

  it('挂了个体且有 id 的行可点 ⇒ 抽屉调 detail 接口并显示档案', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    getDetailMock.mockImplementation(() => ok(individualDetail()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    const rows = wrapper.findAll('[data-testid="lineage-node"]');
    await rows[1].trigger('click');
    await flushPromises();
    await nextTick();

    expect(getDetailMock).toHaveBeenCalledWith('F006', 'si-2');
    const drawer = wrapper.find('[data-testid="drawer-title"]');
    expect(drawer.exists()).toBe(true);
    expect(drawer.text()).toBe('SL-002');
    // 三种「没有」分开说: 父本登记过但档案不可查 / 母本未登记
    expect(wrapper.find('[data-testid="drawer-sire"]').text()).toContain('档案已不可查');
    expect(wrapper.find('[data-testid="drawer-dam"]').text()).toContain('未登记');
    // 去了哪: 原料批次 → 生产批次
    expect(wrapper.find('[data-testid="drawer-batches"]').text()).toContain('MB-2026-002');
    expect(wrapper.find('[data-testid="drawer-group-production"]').text()).toContain('PB-2026-001');
  });

  it('「编辑」跳列表并带 ?keyword=<individualCode>', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    getDetailMock.mockImplementation(() => ok(individualDetail()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    await wrapper.findAll('[data-testid="lineage-node"]')[1].trigger('click');
    await flushPromises();
    await nextTick();

    await wrapper.find('[data-testid="drawer-edit"]').trigger('click');
    expect(pushMock).toHaveBeenCalledWith({
      path: '/warehouse/source-individuals',
      query: { keyword: 'SL-002' },
    });
  });

  it('抽屉读档失败 ⇒ 显示原话; 关掉再点同一头 ⇒ 重新取 (id 没变也得刷掉错误态)', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    getDetailMock
      .mockImplementationOnce(() => Promise.reject(new ApiError('权限不足', 'FORBIDDEN', 403)))
      .mockImplementation(() => ok(individualDetail()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    const row = wrapper.findAll('[data-testid="lineage-node"]')[1];
    await row.trigger('click');
    await flushPromises();
    await nextTick();
    expect(getDetailMock).toHaveBeenCalledTimes(1);
    expect(wrapper.find('[data-testid="drawer-error"]').text()).toContain('权限不足');
    expect(wrapper.find('[data-testid="drawer-identity"]').exists()).toBe(false);

    // 关掉 (el-drawer v-model → false), 再点同一行
    await wrapper.findComponent({ name: 'CompatDrawer' }).vm.$emit('update:modelValue', false);
    await nextTick();
    await row.trigger('click');
    await flushPromises();
    await nextTick();

    expect(getDetailMock).toHaveBeenCalledTimes(2);
    expect(wrapper.find('[data-testid="drawer-error"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="drawer-title"]').text()).toBe('SL-002');
  });

  it('阴性对照: 没有个体 id 的行不可点, 点了也不调 detail', async () => {
    getFullTraceMock.mockImplementation(() => ok(mixedFarthestLayerTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    const salt = wrapper.findAll('[data-testid="lineage-node"]').find((r) => r.text().includes('食盐'))!;
    expect(salt.classes()).not.toContain('is-clickable');
    await salt.trigger('click');
    await flushPromises();
    expect(getDetailMock).not.toHaveBeenCalled();
  });

  // ── 2026-09-15 投屏截图取证的两处 (impeccable critique B 侧) ──────────────
  it('编码只在标题栏出现一次; 正文首行是耳标 + 品种·来源场', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    getDetailMock.mockImplementation(() => ok(individualDetail()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    await wrapper.findAll('[data-testid="lineage-node"]')[1].trigger('click');
    await flushPromises();
    await nextTick();

    const drawer = wrapper.find('[data-testid="individual-drawer"]');
    expect(drawer.exists()).toBe(true);
    // 阳性对照: 标题栏确实念了编码 —— 否则「只出现一次」可能是「一次都没出现」
    expect(wrapper.find('[data-testid="drawer-title"]').text()).toBe('SL-002');
    expect((drawer.text().match(/SL-002/g) ?? []).length).toBe(1);
    // 正文首行: 耳标 + 品种·来源场 (与来源链行上点进来的那一段是同一句)
    expect(wrapper.find('[data-testid="drawer-tag"]').text()).toBe('耳标 12345672');
    expect(wrapper.find('[data-testid="drawer-origin-line"]').text()).toBe('西门塔尔 · 胜龙一号场');
    expect(wrapper.find('[data-testid="drawer-identity"]').text()).not.toContain('SL-002');
  });

  it('「去了哪」原料批次与生产批次两种节点都带图标 (同一份 LineageNodeRow, 左缘对齐)', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    getDetailMock.mockImplementation(() => ok(individualDetail()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    await wrapper.findAll('[data-testid="lineage-node"]')[1].trigger('click');
    await flushPromises();
    await nextTick();

    const batches = wrapper.find('[data-testid="drawer-batches"]');
    const production = wrapper.find('[data-testid="drawer-group-production"]');
    expect(batches.findAll('.lineage-node__icon')).toHaveLength(1);
    expect(production.findAll('.lineage-node__icon')).toHaveLength(1);
    // 图标不是空壳: 两个都真渲染了 svg (nodeTypeIcon 映射到了 Element Plus 图标组件)
    expect(batches.find('.lineage-node__icon svg').exists()).toBe(true);
    expect(production.find('.lineage-node__icon svg').exists()).toBe(true);
    expect(batches.find('[data-testid="lineage-node"]').attributes('data-node-type')).toBe('MATERIAL_BATCH');
    // 原料批次行的内容一样不少: 批次号 / 物料·数量 / 入库日期
    expect(batches.text()).toContain('MB-2026-002');
    expect(batches.text()).toContain('牛胴体 · 250kg');
    expect(batches.text()).toContain('入库：2026-09-09');
    // 「投入量」是来源链上的口径, 这里不该出现
    expect(batches.text()).not.toContain('投入量');
  });

  it('原料批次没有入库日期 ⇒ 不留一个空行', async () => {
    const d = individualDetail();
    d.batches = [{ id: 'mb-2', batchNumber: 'MB-2026-002', materialName: '牛胴体', receiptDate: null }];
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    getDetailMock.mockImplementation(() => ok(d));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    await wrapper.findAll('[data-testid="lineage-node"]')[1].trigger('click');
    await flushPromises();
    await nextTick();

    const batches = wrapper.find('[data-testid="drawer-batches"]');
    expect(batches.text()).not.toContain('入库');
    const lines = batches.findAll('.lineage-node__line').map((l) => l.text());
    expect(lines).toEqual(['牛胴体']);
  });
});

describe('溯源查询页 — 投屏细节 (2026-09-15 截图取证)', () => {
  it('横幅前有图标, 文案本身不变', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    const banner = wrapper.find('[data-testid="source-individual-banner"]');
    expect(banner.find('[data-testid="source-individual-banner-icon"] svg').exists()).toBe(true);
    expect(banner.text()).toBe('本批来自 6 头牛');
  });

  it('「查询时间」是 YYYY-MM-DD HH:mm, 不是浏览器语言的 toLocaleString', async () => {
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace())); // queryTime: 2026-09-15T10:00:00
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    const line = wrapper.find('[data-testid="query-time"]');
    expect(line.exists()).toBe(true);
    expect(line.text()).toBe('查询时间: 2026-09-15 10:00');
    expect(wrapper.text()).not.toMatch(/\d{1,2}\/\d{1,2}\/\d{4}/); // 9/15/2026 这种形状不许出现
  });

  it('对照: 后端没给 queryTime ⇒ 那一行整行不渲染, 也不显示 -', async () => {
    getFullTraceMock.mockImplementation(() => ok({ ...sixCattleTrace(), queryTime: undefined as unknown as string }));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    // 阳性对照: 页面确实渲染到了页尾 (生产卡在), 「没有那一行」不是「整页没渲染」
    expect(wrapper.find('[data-testid="production-card"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="query-time"]').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('查询时间');
    expect(wrapper.findAll('.footer-line').map((l) => l.text())).not.toContain('查询时间: -');
  });

  it('工序「时间」列同样走 dayjs 格式', async () => {
    const t = sixCattleTrace();
    t.processingStages = [
      {
        stageType: 'CUTTING',
        stageName: '分割',
        stageOrder: 1,
        operatorName: '张三',
        durationMinutes: 40,
        startTime: '2026-09-10T08:00:00',
        endTime: '2026-09-10T08:40:00',
      },
    ];
    getFullTraceMock.mockImplementation(() => ok(t));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');

    expect(wrapper.find('[data-testid="processing-table"]').text()).toContain('2026-09-10 08:00 ~ 08:40');
    expect(wrapper.text()).not.toMatch(/\d{1,2}\/\d{1,2}\/\d{4}/);
  });
});

describe('溯源查询页 — 带参直开', () => {
  it('工作区缓存返回追溯时重新读回刚登记的质检', async () => {
    routeMock.query = { batchNumber: 'PB-2026-001' };
    const before = sixCattleTrace();
    before.qualityInspections = [];
    getFullTraceMock.mockResolvedValueOnce({ success: true, data: before }).mockResolvedValue({ success: true, data: sixCattleTrace() });
    const visible = ref(true);
    const parent = mount({ components: { TracePage }, setup: () => ({ visible }),
      template: '<KeepAlive><TracePage v-if="visible" /></KeepAlive>',
    }, { global: { plugins: [ElementPlus], stubs: { ...nuxtPilotStubs } } });
    await flushPromises();
    await showListView(parent as unknown as VueWrapper);
    expect(parent.find('[data-testid="quality-card"]').exists()).toBe(false);
    visible.value = false;
    await nextTick();
    visible.value = true;
    await flushPromises();
    expect(getFullTraceMock).toHaveBeenCalledTimes(2);
    await showListView(parent as unknown as VueWrapper);
    expect(parent.get('[data-testid="quality-card"]').text()).toContain('李四');
    parent.unmount();
  });
  it('质检入口复用本批次ID；生产总量与抽检样本各自展示', async () => {
    const trace = sixCattleTrace();
    Object.assign(trace.production, { batchId: 8, quantity: 22, goodQuantity: 20, defectQuantity: 2, unit: '盒' });
    trace.qualityInspections = [{ inspectionId: 'qc-1', inspectionDate: null, inspectorName: null,
      inspectorId: 93001, result: 'PASS', sampleSize: 5, passCount: 5, failCount: 0, passRate: 100 }];
    getFullTraceMock.mockImplementation(() => ok(trace));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    expect(wrapper.get('[data-testid="production-card"]').text()).toContain('总产量（含不良）22 盒');
    expect(wrapper.get('[data-testid="production-card"]').text()).toContain('合格产出20 盒');
    const table = wrapper.get('[data-testid="quality-table"]');
    expect(table.text()).toContain('抽检合格率');
    expect(table.text()).toContain('100%');
    expect(table.text()).not.toContain('10000%');
    expect(table.text()).not.toContain('PASS');
    expect(table.text()).toContain('编号 #93001');
    await wrapper.get('[data-testid="quality-entry"] button').trigger('click');
    expect(pushMock).toHaveBeenCalledWith({ path: '/quality/inspections', query: { view: 'records', batchId: '8', batchNumber: 'PB-2026-001' } });
    await wrapper.findAll('[data-testid="quality-entry"] button')[1].trigger('click');
    expect(pushMock).toHaveBeenCalledWith({ path: '/quality/recalls', query: { batchId: '8' } });
  });

  it('已出货无质检明确提示缺少依据，旧接口无batchId时不造入口', async () => {
    const trace = sixCattleTrace();
    trace.production.batchId = 8;
    trace.qualityInspections = [];
    getFullTraceMock.mockImplementation(() => ok(trace));
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    expect(wrapper.get('[data-testid="quality-entry"]').text()).toContain('已出货不代表已经质检放行');
    expect(wrapper.get('[data-testid="shipment-card"]').text()).toContain('某超市');
    delete trace.production.batchId;
    await search(wrapper, 'PB-2026-002');
    expect(wrapper.find('[data-testid="quality-entry"]').exists()).toBe(false);
  });
  it('?batchNumber= 存在 ⇒ 挂载即查询, 不用再点按钮', async () => {
    routeMock.query = { batchNumber: 'PB-2026-001' };
    getFullTraceMock.mockImplementation(() => ok(sixCattleTrace()));
    const wrapper = mountPage();
    await flushPromises();
    await nextTick();

    expect(getFullTraceMock).toHaveBeenCalledWith('F006', 'PB-2026-001');
    expect(wrapper.find('[data-testid="production-card"]').exists()).toBe(true);
    expect((wrapper.find('input[data-testid="batch-input"]').element as HTMLInputElement).value).toBe('PB-2026-001');
  });

  it('阴性对照: 没带参 ⇒ 不自动查, 显示空态', async () => {
    const wrapper = mountPage();
    await flushPromises();
    expect(getFullTraceMock).not.toHaveBeenCalled();
    expect(wrapper.find('[data-testid="trace-idle"]').exists()).toBe(true);
  });
});

describe('溯源查询页 — 验厂证据包导出与召回箱数', () => {
  async function loadBatch() {
    const data = sixCattleTrace();
    data.production.batchId = 8;
    getFullTraceMock.mockResolvedValue({ success: true, data });
    const wrapper = mountPage();
    await search(wrapper, 'PB-2026-001');
    return wrapper;
  }
  const urlApi = URL as unknown as { createObjectURL: unknown; revokeObjectURL: unknown };
  beforeEach(() => {
    urlApi.createObjectURL = vi.fn(() => 'blob:x');
    urlApi.revokeObjectURL = vi.fn();
  });

  it('READY ⇒ 下载 ZIP 并提示成功', async () => {
    getEvidencePackMock.mockResolvedValue({ rootBatchNumber: 'PB-2026-001', status: 'READY', missingEvidence: [] });
    exportEvidencePackMock.mockResolvedValue(new Blob(['zip']));
    const wrapper = await loadBatch();
    await wrapper.get('[data-testid="export-evidence-pack"]').trigger('click');
    await flushPromises();
    expect(exportEvidencePackMock).toHaveBeenCalledWith('F006', 'PB-2026-001');
    expect(wrapper.get('[data-testid="evidence-notice"]').text()).toContain('证据齐全');
  });

  it('阴性对照: GAPS ⇒ 逐项列出缺口、不下载、不显示成功', async () => {
    getEvidencePackMock.mockResolvedValue({
      rootBatchNumber: 'PB-2026-001', status: 'GAPS',
      missingEvidence: [{ kind: 'NO_QC_RELEASE', batchNumber: 'PB-2026-001', detail: '没有质检放行记录' }],
    });
    const wrapper = await loadBatch();
    await wrapper.get('[data-testid="export-evidence-pack"]').trigger('click');
    await flushPromises();
    expect(exportEvidencePackMock).not.toHaveBeenCalled();
    const text = wrapper.get('[data-testid="evidence-notice"]').text();
    expect(text).toContain('没有质检放行记录');
    expect(text).toContain('证据不齐全');
    expect(text).not.toContain('证据齐全，');
  });

  it('阴性对照: 接口失败 ⇒ 显示失败原话，不显示成功', async () => {
    getEvidencePackMock.mockRejectedValue(new Error('服务暂不可用'));
    const wrapper = await loadBatch();
    await wrapper.get('[data-testid="export-evidence-pack"]').trigger('click');
    await flushPromises();
    const text = wrapper.get('[data-testid="evidence-notice"]').text();
    expect(text).toContain('服务暂不可用');
    expect(text).not.toContain('已下载');
  });

  it('箱数已折算 ⇒ 显示 N 箱', async () => {
    getRecallImpactMock.mockResolvedValue({
      rootType: 'PRODUCTION_BATCH', rootId: '8',
      boxExposure: {
        stock: { complete: true, totalBoxQuantity: '12', knownSourceCount: 1, unknownSourceCount: 0 },
        shipped: { complete: true, totalBoxQuantity: '30', knownSourceCount: 2, unknownSourceCount: 0 },
        gaps: [],
      },
    });
    const wrapper = await loadBatch();
    expect(wrapper.get('[data-testid="recall-box-stock"]').text()).toContain('12 箱');
    expect(wrapper.get('[data-testid="recall-box-shipped"]').text()).toContain('30 箱');
  });

  it('阴性对照: 无箱规 ⇒ 「无法折算」并写原因，⛔ 不显示 0 箱', async () => {
    getRecallImpactMock.mockResolvedValue({
      rootType: 'PRODUCTION_BATCH', rootId: '8',
      boxExposure: {
        stock: { complete: false, totalBoxQuantity: null, knownBoxSubtotal: null, knownSourceCount: 0, unknownSourceCount: 1 },
        shipped: { complete: false, totalBoxQuantity: null, knownSourceCount: 0, unknownSourceCount: 1 },
        gaps: [{ code: 'PACKAGING_SNAPSHOT_MISSING', message: '成品批次 fg-1 没有包装快照' }],
      },
    });
    const wrapper = await loadBatch();
    const card = wrapper.get('[data-testid="recall-box-card"]').text();
    expect(card).toContain('无法折算');
    expect(card).toContain('没有包装快照');
    expect(card).not.toMatch(/(^|[^\d])0 箱/);
  });

  it('B8 追溯范围内没有成品批次时提示成品入库；B190 复验数据按缺口指向核对入口', async () => {
    const unknownTotals = { complete: false, totalBoxQuantity: null, knownBoxSubtotal: null, knownSourceCount: 0, unknownSourceCount: 1 };
    getRecallImpactMock.mockResolvedValue({
      rootType: 'PRODUCTION_BATCH', rootId: '8',
      boxExposure: {
        stock: unknownTotals, shipped: unknownTotals,
        gaps: [
          { code: 'FINISHED_BATCH_SCOPE_EMPTY', message: '追溯范围没有可核验的成品批次, 箱数保持未知' },
        ],
      },
    });
    const wrapper = await loadBatch();
    const stock = wrapper.get('[data-testid="recall-box-stock"]').text();
    expect(stock).toContain('没有成品入库批次');
    expect(stock).not.toContain('缺少箱规');
    getRecallImpactMock.mockResolvedValue({
      rootType: 'PRODUCTION_BATCH', rootId: '8',
      boxExposure: { stock: unknownTotals, shipped: { ...unknownTotals, unknownSourceCount: 2 }, gaps: [
        { code: 'BOX_PACKAGING_SNAPSHOT_UNKNOWN', message: 'x' },
        { code: 'SHIPMENT_EDGE_FACT_MISSING', message: 'y' },
        { code: 'SHIPMENT_DEDUCTION_INCOMPLETE', message: 'z' },
      ] },
    });
    const other = await loadBatch();
    expect(other.get('[data-testid="recall-box-stock"]').text()).toContain('1 项资料不完整');
    expect(other.get('[data-testid="recall-box-shipped"]').text()).toContain('2 项资料不完整');
    const card = other.get('[data-testid="recall-box-card"]').text();
    expect(card).toContain('在「SKU 管理」为该产品配置每箱数量');
    expect(card).toContain('在销售订单详情的「发货记录」中按单号核对');
    expect(card).toContain('对照成品库存与发运记录');
    expect(card).not.toMatch(/(^|[^\d])0 箱/);
  });

  it('阴性对照: 影响面接口失败 ⇒ 显示取不到，不显示箱数', async () => {
    const wrapper = await loadBatch();
    expect(wrapper.get('[data-testid="recall-box-error"]').text()).toContain('暂时取不到');
    expect(wrapper.find('[data-testid="recall-box-stock"]').exists()).toBe(false);
  });
});
