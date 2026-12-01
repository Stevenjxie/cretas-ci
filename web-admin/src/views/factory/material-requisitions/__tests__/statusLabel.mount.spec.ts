import { nuxtPilotStubs } from '@/components/compat/testStubs';
/**
 * REQ-STATUS-DRAFT-1201: 领料单列表状态列直接显示原始枚举「DRAFT」。
 * 根因: 页面内 statusMap 漏了后端 FactoryMaterialRequisition.Status.DRAFT, 兜底又是 `|| row.status`。
 *
 * 守的行为: 用户看到的状态单元格 / 详情弹窗 / 筛选下拉里, 任何一个后端状态都不许出现原始枚举英文码;
 * 未登记状态先用后端 statusDisplayName, 再用「未知状态」。
 * 在页面真实入口 (mount list.vue + 真实 i18n) 上断言渲染出的文本。
 */
import { flushPromises, mount } from '@vue/test-utils';
import { computed, defineComponent, h, inject, provide } from 'vue';
import type { ComputedRef } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';

const harness = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
}));

vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('@/api/factoryWarehouse', () => ({
  listWarehouses: vi.fn().mockResolvedValue({ success: true, data: [] }),
}));
vi.mock('@/api/request', () => ({
  get: (...args: unknown[]) => harness.get(...args),
  post: (...args: unknown[]) => harness.post(...args),
  put: (...args: unknown[]) => harness.put(...args),
  default: { get: vi.fn() },
}));
vi.mock('@/components/compat/messages', () => ({ useCompatMessages: () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
  ElMessageBox: { confirm: vi.fn().mockResolvedValue('confirm') },
}) }));

import RequisitionList from '../list.vue';

const ROWS_KEY = 'stub-table-rows';

const TableStub = defineComponent({
  name: 'ElTable',
  props: { data: { type: Array, default: () => [] } },
  setup(props, { slots }) {
    provide(ROWS_KEY, computed(() => props.data));
    return () => h('div', { class: 'stub-table' }, slots.default?.());
  },
});

const TableColumnStub = defineComponent({
  name: 'ElTableColumn',
  setup(_props, { slots }) {
    const rows = inject<ComputedRef<unknown[]>>(ROWS_KEY, computed(() => []));
    return () => h('div', rows.value.map((row) => h('div', slots.default?.({ row }))));
  },
});

const ButtonStub = defineComponent({
  name: 'ElButton',
  emits: ['click'],
  setup(_props, { slots, emit }) {
    return () => h('button', { onClick: () => emit('click') }, slots.default?.());
  },
});

/** 选项 stub: 渲染 label, 才能断言下拉里用户看到的文字。 */
const OptionStub = defineComponent({
  name: 'ElOption',
  props: { label: { type: String, default: '' }, value: { type: String, default: '' } },
  setup(props) {
    return () => h('li', { class: 'status-option', 'data-value': props.value }, props.label);
  },
});

const PassThrough = (name: string) => defineComponent({
  name,
  setup(_props, { slots }) {
    return () => h('div', slots.default?.());
  },
});

const stubs = {
  ...nuxtPilotStubs,
  CompatTable: TableStub,
  CompatTableColumn: TableColumnStub,
  CompatButton: ButtonStub,
  CompatOption: OptionStub,
  CompatTag: PassThrough('ElTag'),
  CompatSelect: PassThrough('ElSelect'),
  CompatPagination: PassThrough('ElPagination'),
  CompatDialog: PassThrough('ElDialog'),
  CompatForm: PassThrough('ElForm'),
  CompatFormItem: PassThrough('ElFormItem'),
  ElDescriptions: PassThrough('ElDescriptions'),
  ElDescriptionsItem: PassThrough('ElDescriptionsItem'),
  CompatDescriptions: PassThrough('ElDescriptions'),
  CompatDescriptionsItem: PassThrough('ElDescriptionsItem'),
  CompatInput: PassThrough('ElInput'),
  CompatInputNumber: PassThrough('ElInputNumber'),
  CompatAlert: PassThrough('ElAlert'),
};

function row(status: string, statusDisplayName?: string | null) {
  return { id: 'REQ-1', requisitionNo: 'MR-20261201-0001', status, statusDisplayName, items: [] };
}

async function mountWith(r: ReturnType<typeof row>) {
  harness.get.mockImplementation(async (url: string) => {
    if (url.endsWith('/material-requisitions/REQ-1')) return { success: true, data: r };
    return { success: true, data: { content: [r], totalElements: 1 } };
  });
  const wrapper = mount(RequisitionList, { global: { stubs } });
  await flushPromises();
  return wrapper;
}

describe('领料单状态展示 — 不许出现原始枚举', () => {
  beforeEach(() => {
    Object.values(harness).forEach((fn) => fn.mockReset());
  });

  it('DRAFT 在列表状态列显示「草稿」, 渲染文本不含 DRAFT', async () => {
    const wrapper = await mountWith(row('DRAFT', '草稿'));
    const table = wrapper.find('.stub-table');
    expect(table.exists(), '表格没渲染出来 —— 闸自己瞎了').toBe(true);
    expect(table.text()).toContain('草稿');
    expect(wrapper.text()).not.toContain('DRAFT');
  });

  it('DRAFT 即使后端没给 statusDisplayName 也显示「草稿」(映射本身覆盖 DRAFT)', async () => {
    const wrapper = await mountWith(row('DRAFT', null));
    expect(wrapper.find('.stub-table').text()).toContain('草稿');
    expect(wrapper.text()).not.toContain('DRAFT');
  });

  it('详情弹窗里 DRAFT 也显示「草稿」', async () => {
    const wrapper = await mountWith(row('DRAFT', null));
    const detailBtn = wrapper.findAll('button').find((b) => b.text() === '详情');
    expect(detailBtn, '渲染不出「详情」按钮 —— 闸自己瞎了').toBeTruthy();
    await detailBtn!.trigger('click');
    await flushPromises();
    expect(harness.get.mock.calls.some(([u]) => String(u).endsWith('/material-requisitions/REQ-1')),
      '没有请求详情接口 —— 详情弹窗没被打开').toBe(true);
    expect(wrapper.text()).not.toContain('DRAFT');
    expect(wrapper.text().match(/草稿/g)?.length ?? 0).toBeGreaterThanOrEqual(2);
  });

  it('状态筛选下拉含「草稿」(value=DRAFT), 且选项文字里没有原始枚举', async () => {
    const wrapper = await mountWith(row('PENDING'));
    const codes = ['DRAFT', 'PENDING', 'PICKING', 'TRANSFERRED', 'ISSUED', 'IN_USE', 'CLOSED', 'CANCELLED'];
    const options = wrapper.findAll('.status-option').filter((o) => codes.includes(o.attributes('data-value') ?? ''));
    const draft = options.find((o) => o.attributes('data-value') === 'DRAFT');
    expect(draft, '筛选下拉里没有 DRAFT 选项').toBeTruthy();
    expect(draft!.text()).toBe('草稿');
    expect(options).toHaveLength(8);
    for (const o of options) expect(o.text()).not.toMatch(/^[A-Z_]+$/);
  });

  it('未知状态 FOO: 有 statusDisplayName 显示它, 绝不显示 FOO', async () => {
    const wrapper = await mountWith(row('FOO', '待复核'));
    const table = wrapper.find('.stub-table');
    expect(table.text()).toContain('待复核');
    expect(wrapper.text()).not.toContain('FOO');
  });

  it('未知状态 FOO 且 statusDisplayName 为空: 显示「未知状态」, 绝不显示 FOO', async () => {
    for (const empty of [null, '', '  ']) {
      const wrapper = await mountWith(row('FOO', empty));
      expect(wrapper.find('.stub-table').text()).toContain('未知状态');
      expect(wrapper.text()).not.toContain('FOO');
      wrapper.unmount();
    }
  });
});
