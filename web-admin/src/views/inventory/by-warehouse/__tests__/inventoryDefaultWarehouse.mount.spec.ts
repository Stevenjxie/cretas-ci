import { mount, flushPromises } from '@vue/test-utils';
import { describe, it, expect, vi, beforeEach } from 'vitest';
import ElementPlus, { ElSelect } from 'element-plus';
import InventoryByWarehouse from '../index.vue';

/**
 * 分仓库存查询默认仓库：默认的总仓(WH-LOG)没有批次、别的仓有批次时，
 * 自动换到第一个有批次的仓库，不再让用户一进来看到空表。
 */

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F001' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: false }) }));

const apiGet = vi.fn();
vi.mock('@/api/request', () => ({ get: (...args: unknown[]) => apiGet(...args) }));

const warehouses = [
  { id: 'wh-log', factoryId: 'F001', code: 'WH-LOG', name: '物流仓', type: 'LOGISTICS', isActive: true },
  { id: 'wh-raw', factoryId: 'F001', code: 'WH-RAW', name: '原料仓', type: 'RAW', isActive: true },
];

function inventoryFor(warehouseId: string, materials: Array<Record<string, unknown>>) {
  return {
    success: true,
    data: {
      factoryId: 'F001', warehouseId, warehouseCode: warehouseId, warehouseName: warehouseId, warehouseType: 'RAW',
      materials, products: [], materialCount: materials.length, productCount: 0,
    },
  };
}

function wire(batchesByWarehouse: Record<string, Array<Record<string, unknown>>>) {
  apiGet.mockImplementation((rawUrl: unknown) => {
    const url = String(rawUrl ?? '');
    if (url.includes('/factories/network')) return Promise.resolve({ success: true, data: [{ factoryId: 'F001', factoryName: '测试厂' }] });
    if (url.includes('/factory/warehouses')) return Promise.resolve({ success: true, data: warehouses });
    const m = url.match(/warehouseId=([^&]+)/);
    if (m) {
      const id = decodeURIComponent(m[1]);
      return Promise.resolve(inventoryFor(id, batchesByWarehouse[id] ?? []));
    }
    return Promise.resolve({ success: true, data: [] });
  });
}

async function settle() {
  for (let i = 0; i < 6; i += 1) await flushPromises();
}

const requestedWarehouses = () => apiGet.mock.calls
  .map(([url]) => String(url).match(/warehouseId=([^&]+)/)?.[1])
  .filter(Boolean);

beforeEach(() => { apiGet.mockReset(); });

describe('分仓库存查询 —— 默认仓库自动换到有批次的仓库', () => {
  it('总仓为空、原料仓有批次：最终停在原料仓并加载其批次', async () => {
    wire({ 'wh-raw': [{ id: 'b1', batchNumber: 'RAW-001', materialName: '鲜牛腱', currentQuantity: 100, quantityUnit: 'kg' }] });
    const wrapper = mount(InventoryByWarehouse, { global: { plugins: [ElementPlus] } });
    await settle();
    const calls = requestedWarehouses();
    expect(calls[0]).toBe('wh-log');
    expect(calls[calls.length - 1]).toBe('wh-raw');
    expect(wrapper.text()).toContain('原料仓');
    wrapper.unmount();
  });

  it('自动查原料仓期间手动选盐化仓，迟到的原料仓响应不影响盐化仓汇总', async () => {
    const salted = { id: 'wh-salted', factoryId: 'F001', code: 'SALTED-01', name: '盐化仓(代加工)', type: 'RAW', isActive: true };
    let resolveRaw!: (snapshot: ReturnType<typeof inventoryFor>) => void;
    const pendingRaw = new Promise<ReturnType<typeof inventoryFor>>((resolve) => { resolveRaw = resolve; });
    const saltedSnapshot = inventoryFor(salted.id, []);
    Object.assign(saltedSnapshot.data, { warehouseCode: salted.code, warehouseName: salted.name });
    apiGet.mockImplementation((url: string) => {
      if (url.includes('/factories/network')) return { success: true, data: [{ factoryId: 'F001', factoryName: '测试厂' }] };
      if (url.includes('/factory/warehouses')) return { success: true, data: [...warehouses, salted] };
      if (url.endsWith('warehouseId=wh-log')) return inventoryFor('wh-log', []);
      if (url.endsWith('warehouseId=wh-raw')) return pendingRaw;
      if (url.endsWith('warehouseId=wh-salted')) return saltedSnapshot;
      throw new Error(`Unexpected URL: ${url}`);
    });

    const wrapper = mount(InventoryByWarehouse, { global: { plugins: [ElementPlus] } });
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {});
    try {
      await settle();
      const requestsBeforeManualPick = requestedWarehouses();
      expect(requestsBeforeManualPick[requestsBeforeManualPick.length - 1]).toBe('wh-raw');
      const warehouseSelect = wrapper.findAllComponents(ElSelect)[1];
      warehouseSelect.vm.$emit('update:modelValue', salted.id);
      warehouseSelect.vm.$emit('change', salted.id);
      await settle();
      const summaryBeforeRawReturns = wrapper.element.querySelector('.summary-card')?.textContent;

      resolveRaw(inventoryFor('wh-raw', [{ id: 'raw-1', materialName: '鲜牛腱' }]));
      await settle();

      expect(consoleError.mock.calls.flat().map(String).join('\n'))
        .not.toContain('库存响应范围不一致或批次数据不完整');
      expect(summaryBeforeRawReturns).toContain('SALTED-01');
      expect(requestedWarehouses().slice(requestsBeforeManualPick.length)).toEqual(['wh-salted']);
      expect(wrapper.get('.summary-card').text()).toContain('SALTED-01');
      expect(wrapper.findAll('.summary-card .summary-item .summary-value').slice(1).map((item) => item.text()))
        .toEqual(['0', '0']);
      expect(wrapper.text()).not.toContain('库存响应范围不一致或批次数据不完整');
    } finally {
      consoleError.mockRestore();
      wrapper.unmount();
    }
  });

  it('阴性对照: 总仓本身有批次时不换仓，从不请求别的仓', async () => {
    wire({ 'wh-log': [{ id: 'b2', batchNumber: 'LOG-001', materialName: '包材', currentQuantity: 5, quantityUnit: 'kg' }] });
    const wrapper = mount(InventoryByWarehouse, { global: { plugins: [ElementPlus] } });
    await settle();
    expect(requestedWarehouses().length).toBeGreaterThan(0);
    expect(requestedWarehouses().every((id) => id === 'wh-log')).toBe(true);
    wrapper.unmount();
  });

  it('阴性对照: 所有仓库都没有批次时回到总仓，不停在别的仓', async () => {
    wire({});
    const wrapper = mount(InventoryByWarehouse, { global: { plugins: [ElementPlus] } });
    await settle();
    const calls = requestedWarehouses();
    expect(calls).toContain('wh-raw');
    expect(calls[calls.length - 1]).toBe('wh-log');
    wrapper.unmount();
  });

  it('总仓只有成品批次、原料为空时仍换到有原料批次的仓库（页面默认先看原料）', async () => {
    apiGet.mockImplementation((rawUrl: unknown) => {
      const url = String(rawUrl ?? '');
      if (url.includes('/factories/network')) return Promise.resolve({ success: true, data: [{ factoryId: 'F001', factoryName: '测试厂' }] });
      if (url.includes('/factory/warehouses')) return Promise.resolve({ success: true, data: warehouses });
      const id = decodeURIComponent(url.match(/warehouseId=([^&]+)/)?.[1] ?? '');
      const base = inventoryFor(id, id === 'wh-raw' ? [{ id: 'b3', batchNumber: 'RAW-009', materialName: '鲜牛腱', currentQuantity: 9, quantityUnit: 'kg' }] : []);
      if (id === 'wh-log') { base.data.productCount = 1; (base.data as Record<string, unknown>).products = [{ id: 'p1', batchNumber: 'FG-1', productName: '成品', currentQuantity: 1, quantityUnit: 'kg' }]; }
      return Promise.resolve(base);
    });
    const wrapper = mount(InventoryByWarehouse, { global: { plugins: [ElementPlus] } });
    await settle();
    const calls = requestedWarehouses();
    expect(calls[calls.length - 1]).toBe('wh-raw');
    wrapper.unmount();
  });
});
