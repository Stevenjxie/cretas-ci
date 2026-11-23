import { flushPromises, mount } from '@vue/test-utils';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ProcessCheckRow } from '@/api/processChecks';
import { nuxtUiStubs } from '@/__tests__/helpers/nuxtUiStubs';
import Page from './index.vue';

const get = vi.hoisted(() => vi.fn());
vi.mock('@/api/request', () => ({ get }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'IT-PROCESS-QC' }) }));

const recordsUrl = '/IT-PROCESS-QC/quality/process-checks';
const result = {
  records: {
    content: [{
      id: 81, checkedAt: '2026-11-22T09:30:00', batchNumber: 'LOT-002', productTypeId: 'P2', productName: '包子',
      stageName: '抽样称重', type: 'WEIGHT_CHECK', typeName: '称重检测', operatorName: null,
      inputWeight: null, outputWeight: 0, passCount: null, failCount: null, productTemperature: null, notes: '样品回线',
    } satisfies ProcessCheckRow],
    totalElements: 95,
    totalPages: 5,
  },
  typeCounts: [
    { type: 'INSPECTION', typeName: '检验', count: 0 },
    { type: 'QUALITY_CHECK', typeName: '品控', count: 0 },
    { type: 'METAL_DETECTION', typeName: '金属检测', count: 0 },
    { type: 'WEIGHT_CHECK', typeName: '称重检测', count: 95 },
  ],
};

function mountPage() {
  return mount(Page, { global: { stubs: {
    ...nuxtUiStubs,
    UCard: { template: '<article><slot /></article>' },
    UFormField: { props: ['label'], template: '<label>{{ label }}<slot /></label>' },
    UTable: {
      props: ['data', 'columns', 'loading'],
      template: `<table><tbody>
        <tr v-for="row in data" :key="row.id"><td v-for="column in columns" :key="column.id">
          <slot :name="column.id + '-cell'" :row="{ original: row }">{{ column.accessorFn?.(row) }}</slot>
        </td></tr>
        <tr v-if="!data.length"><td><slot name="empty" /></td></tr>
      </tbody></table>`,
    },
  } } });
}

beforeEach(() => {
  get.mockReset();
  get.mockImplementation((url: string) => Promise.resolve({
    success: true,
    data: url === recordsUrl ? result : { content: [{ id: 'P2', name: '包子' }] },
  }));
});

describe('过程抽检记录', () => {
  it('渲染四类汇总、分页和只读表格，保留真实 0 且空值显示破折号', async () => {
    const page = mountPage();
    await flushPromises();
    expect(page.get('h1').text()).toBe('过程抽检记录');
    expect(page.findAll('article').map(card => card.text())).toEqual(['检验0', '品控0', '金属检测0', '称重检测95']);
    expect(page.findAll('td').map(cell => cell.text())).toEqual([
      '2026-11-22 09:30:00', 'LOT-002', '包子', '抽样称重', '称重检测', '—', '—', '0', '—', '样品回线',
    ]);
    expect(page.text()).toContain('共 95 条');
    expect(page.getComponent(nuxtUiStubs.UPagination).props('total')).toBe(95);
    expect(get).toHaveBeenCalledWith(recordsUrl, { params: { page: 1, size: 20 }, _silent: true });
    page.unmount();
  });

  it('提交日期、检验类型、产品和批次号，分页保留已提交的筛选', async () => {
    const page = mountPage();
    await flushPromises();
    const [from, to, batch] = page.findAll('input');
    await from.setValue('2026-11-01');
    await to.setValue('2026-11-22');
    await batch.setValue('  LOT-002  ');
    page.getComponent({ name: 'USelect' }).vm.$emit('update:modelValue', 'WEIGHT_CHECK');
    const product = page.getComponent({ name: 'USelectMenu' });
    expect(product.props('items')).toContainEqual({ label: '包子', value: 'P2' });
    product.vm.$emit('update:modelValue', 'P2');
    await page.get('form').trigger('submit');
    await flushPromises();
    const filters = {
      dateFrom: '2026-11-01', dateTo: '2026-11-22', type: 'WEIGHT_CHECK', productTypeId: 'P2', batchNumber: 'LOT-002',
    };
    expect(get).toHaveBeenLastCalledWith(recordsUrl, { params: { ...filters, page: 1, size: 20 }, _silent: true });

    await batch.setValue('尚未提交');
    page.getComponent(nuxtUiStubs.UPagination).vm.$emit('update:page', 2);
    await flushPromises();
    expect(get).toHaveBeenLastCalledWith(recordsUrl, { params: { ...filters, page: 2, size: 20 }, _silent: true });
    page.unmount();
  });

  it('遵守日期边界，查询失败后显示服务端消息且清除旧记录', async () => {
    const page = mountPage();
    await flushPromises();
    const [from, to] = page.findAll('input');
    await from.setValue('2026-11-22');
    await to.setValue('2026-11-01');
    expect(page.text()).toContain('开始日期晚于结束日期');
    await page.get('form').trigger('submit');
    expect(get).toHaveBeenCalledTimes(2);

    get.mockResolvedValueOnce({ success: false, data: null, message: '质检权限已更新，请重新登录' });
    await to.setValue('2026-11-22');
    await page.get('form').trigger('submit');
    await flushPromises();
    expect(page.text()).toContain('质检权限已更新，请重新登录');
    expect(page.find('table').exists()).toBe(false);
    expect(page.text()).not.toContain('95');
    page.unmount();
  });
});
