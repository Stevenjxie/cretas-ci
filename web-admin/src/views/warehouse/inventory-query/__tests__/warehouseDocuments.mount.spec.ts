import { flushPromises, mount } from '@vue/test-utils';
import { beforeEach, expect, it, vi } from 'vitest';
import ElementPlus from 'element-plus';
import { utils } from 'xlsx';
import WarehouseDocuments from '../WarehouseDocuments.vue';

const { get, writeFile } = vi.hoisted(() => ({ get: vi.fn(), writeFile: vi.fn() }));
vi.mock('@/api/request', () => ({ get }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F1' }) }));
vi.mock('xlsx', async (importOriginal) => ({
  ...await importOriginal<typeof import('xlsx')>(), writeFile,
}));

const purchase = {
  documentNumber: 'PR-100', documentType: 'PURCHASE_RECEIPT', direction: 'IN', warehouseName: '总仓',
  status: 'CONFIRMED', documentDate: '2026-12-11', quantity: 5, unit: '盒', amount: 1234,
};
const transfer = { ...purchase, documentNumber: 'TR-200', documentType: 'TRANSFER', direction: 'OUT' };

beforeEach(() => {
  get.mockReset();
  writeFile.mockClear();
});

it.each([
  { list: false, export: false, column: false },
  { list: true, export: true, column: true },
  { list: true, export: false, column: false },
])('renders document rows and exports only permitted columns ($list / $export)', async (visibility) => {
  get.mockImplementation(async (url: string) => {
    if (url === '/F1/inventory/warehouses') return { success: true, data: [{ id: 'w1', name: '总仓' }] };
    const params = new URL(url, 'http://localhost').searchParams;
    if (params.get('size') === '50') {
      return { success: true, data: { rows: [purchase], hasNext: true, showAmount: visibility.list } };
    }
    const first = params.get('page') === '0';
    return {
      success: true,
      data: { rows: [first ? purchase : transfer], hasNext: first, showAmount: visibility.export },
    };
  });
  const wrapper = mount(WarehouseDocuments, { global: { plugins: [ElementPlus] } });
  try {
    await flushPromises();
    expect(wrapper.text()).toContain('采购入库');
    expect(wrapper.text()).toContain('PR-100');
    expect(wrapper.text().includes('金额')).toBe(visibility.list);
    const exportButton = wrapper.findAll('button').find(button => button.text() === '导出 Excel');
    expect(exportButton).toBeDefined();
    await exportButton!.trigger('click');
    await vi.waitFor(() => expect(writeFile).toHaveBeenCalledTimes(1), { timeout: 10_000 });
    const [workbook] = writeFile.mock.calls[0]!;
    const [header, ...rows] = utils.sheet_to_json<unknown[]>(workbook.Sheets.Sheet1, { header: 1 });
    expect(header).toEqual(['单号', '单据类型', '方向', '仓库', '状态', '日期', '数量', '单位',
      ...(visibility.column ? ['金额'] : [])]);
    expect(rows.map(row => row.slice(0, 3))).toEqual([['PR-100', '采购入库', '入'], ['TR-200', '调拨', '出']]);
    expect(rows.every(row => row.includes(1234))).toBe(visibility.column);
    expect(get).toHaveBeenCalledWith('/F1/inventory/documents?page=1&size=200');
  } finally {
    wrapper.unmount();
  }
});
