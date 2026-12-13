import { flushPromises, shallowMount } from '@vue/test-utils';
import { expect, it, vi } from 'vitest';
import { get } from '@/api/request';
import ThreePriceComparison from '../ThreePriceComparison.vue';

vi.mock('@/api/request', () => ({ get: vi.fn() }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'demo' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));

const incomplete = { standardCost: null, actualCost: 12, overBudget: false };
const normal = { standardCost: 10, actualCost: 0, variancePct: -100, overBudget: false };
const over = { standardCost: 10, actualCost: 12, variancePct: 20, overBudget: true };

async function renderRows(data: object[]) {
  vi.mocked(get).mockResolvedValue({ success: true, data });
  const page = shallowMount(ThreePriceComparison, {
    global: {
      stubs: {
        ElAlert: true, ElTable: true, ElTableColumn: true, ElTag: true, ElTooltip: true,
        ElEmpty: true, ElButton: true, ElSelect: true, ElOption: true, ElCheckbox: true,
      },
    },
  });
  await flushPromises();
  return page;
}

it.each([
  ['no comparisons', Array(200).fill(incomplete), '共 200 个 SKU，200 个口径不全无法比较，暂无可比较的 SKU'],
  ['mixed', [normal, incomplete, { standardCost: 10, actualCost: null }], '共 3 个 SKU，已比较 1 个，均未超支，2 个口径不全无法比较'],
  ['over budget', [normal, over, incomplete], '共 3 个 SKU，已比较 2 个，其中 1 个超支（偏差超过阈值），1 个口径不全无法比较'],
  ['all compared', [normal, normal], '共 2 个 SKU，已比较 2 个，均未超支'],
  ['masked', [{ ...incomplete, overheadStatus: 'HIDDEN_BY_PERMISSION', overBudget: true }], '共 1 个 SKU，标记超支 1 个，成本已隐藏，无法确认可比较数量'],
] as const)('%s', async (_, data, title) => {
  const page = await renderRows([...data]);
  expect(page.get('el-alert-stub').attributes('title')).toBe(title);
});

it('does not infer a budget verdict from an empty filtered response', async () => {
  const page = await renderRows([incomplete]);
  vi.mocked(get).mockResolvedValue({ success: true, data: [] });
  const checkbox = page.getComponent({ name: 'ElCheckbox' });
  checkbox.vm.$emit('update:modelValue', true);
  checkbox.vm.$emit('change', true);
  await flushPromises();
  expect(get).toHaveBeenLastCalledWith(expect.stringContaining('overBudgetOnly=true'));
  expect(page.get('el-empty-stub').attributes('description')).toBe('没有符合筛选条件的 SKU');
});
