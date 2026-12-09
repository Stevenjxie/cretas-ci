/**
 * B150 选 A (BI-EXCEL-PARSE-1210, 三审 N2): 大文件异步解析的预览行。
 * Python /excel/auto-parse-status 对无价格权限的人把金额列置 null 并列在 maskedColumns。
 * 预览表对这些格显示「按权限不显示」, 不显示空白或 0; 有价格权限时原值照常 (阳性对照)。
 * 真实入口: el-upload on-change → handleUpload → runUploadAndAnalyze (>50MB) → runUploadAsync。
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import type { VueWrapper } from '@vue/test-utils';

const HEADERS = ['产品名称', '数量', '销售额'];
const status = vi.fn();

vi.mock('@/api/smartbi', () => ({
  uploadAndAnalyze: vi.fn(),
  uploadFileAsync: vi.fn(async () => ({ success: true, uploadId: 91 })),
  pollUploadStatus: (...a: unknown[]) => status(...a),
  confirmUploadAndPersist: vi.fn(),
  detectTableRegions: vi.fn(async () => ({ success: false, totalRegions: 0, regions: [] })),
}));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canViewPrice: true, canWrite: () => true }),
}));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'F_TEST', user: { factoryId: 'F_TEST' } }),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/utils/echarts', () => ({
  default: {
    init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn(), on: vi.fn() }),
    graphic: { LinearGradient: class {} },
  },
}));
vi.mock('@/components/smartbi', () => ({
  KPICard: { template: '<div class="kpi-card-stub" />' },
  AIInsightPanel: { template: '<div class="ai-insight-stub" />' },
}));

import ExcelUpload from '../ExcelUpload.vue';
import { PRICE_MASKED_TEXT } from '../analysis/priceMask';

// ── element-plus 桩 ────────────────────────────────────────────────
// el-table 把 :data 交给子 column, el-table-column 渲染 header slot +
// 逐行的 default slot —— 与真组件同形, 所以断言看的是真的渲染结果。
const TableStub = {
  name: 'ElTableStub',
  props: ['data'],
  provide(this: { data: unknown[] }) {
    return { tableRows: () => this.data || [] };
  },
  template: '<div class="el-table-stub"><slot /></div>',
};

const TableColumnStub = {
  name: 'ElTableColumnStub',
  props: ['prop', 'label'],
  inject: { tableRows: { default: () => () => [] as unknown[] } },
  template: `
    <div class="col-stub" :data-prop="prop" :data-label="label">
      <div class="col-header"><slot name="header" /></div>
      <div class="col-cell" v-for="(row, i) in tableRows()" :key="i">
        <slot v-bind="{ row: row, $index: i }" />
      </div>
    </div>`,
};

const SelectStub = {
  name: 'ElSelectStub',
  props: ['modelValue'],
  emits: ['update:modelValue', 'change'],
  template: '<div class="el-select-stub" />',
};

const UploadStub = {
  name: 'ElUploadStub',
  props: ['onChange'],
  template: '<div class="el-upload-stub"><slot /></div>',
};

const passthrough = (cls: string) => ({ template: `<div class="${cls}"><slot /></div>` });

const stubs = {
  'el-upload': UploadStub,
  'el-table': TableStub,
  'el-table-column': TableColumnStub,
  'el-select': SelectStub,
  'el-option': { props: ['label', 'value'], template: '<div class="el-option-stub" />' },
  'el-card': passthrough('el-card'),
  'el-steps': passthrough('el-steps'),
  'el-step': passthrough('el-step'),
  'el-icon': passthrough('el-icon'),
  'el-tag': passthrough('el-tag'),
  'el-button': { emits: ['click'], template: '<button @click="$emit(\'click\')"><slot /></button>' },
  'el-progress': passthrough('el-progress'),
  'el-breadcrumb': passthrough('el-breadcrumb'),
  'el-breadcrumb-item': passthrough('el-breadcrumb-item'),
  'el-dialog': passthrough('el-dialog'),
  'el-radio-group': passthrough('el-radio-group'),
  'el-radio': passthrough('el-radio'),
  'el-result': passthrough('el-result'),
};

async function parseLarge(payload: Record<string, unknown>): Promise<VueWrapper> {
  status.mockResolvedValue({
    success: true, uploadId: 91, status: 'COMPLETED', rowCount: 2, columnCount: 3,
    fieldMappings: [], headers: HEADERS, ...payload,
  });
  const wrapper = mount(ExcelUpload, { global: { stubs, directives: { loading: () => undefined } } });
  const onChange = wrapper.findComponent(UploadStub).props('onChange') as (f: unknown) => Promise<unknown>;
  const raw = new File(['x'], 'big.csv', { type: 'text/csv' });
  Object.defineProperty(raw, 'size', { value: 60 * 1024 * 1024 });
  await onChange({ name: 'big.csv', raw });
  await flushPromises();
  await flushPromises();
  return wrapper;
}

function cells(wrapper: VueWrapper, header: string): string[] {
  const col = wrapper.findAllComponents(TableColumnStub).find((c) => c.props('prop') === header);
  expect(col, `预览表里应有列 ${header}`).toBeTruthy();
  return col!.findAll('.col-cell').map((c) => c.text());
}

beforeEach(() => { status.mockReset(); });

describe('ExcelUpload 异步解析预览: 按价格权限遮盖', () => {
  it('无价格权限: 遮盖列每格「按权限不显示」, 不是空白或 0; 数量与产品照常', async () => {
    const wrapper = await parseLarge({
      previewData: [{ 产品名称: '鸡腿', 数量: 120, 销售额: null }, { 产品名称: '鸡翅', 数量: 80, 销售额: null }],
      maskedColumns: ['销售额'], priceRestricted: true,
    });
    expect(status).toHaveBeenCalledTimes(1);
    expect(cells(wrapper, '销售额')).toEqual([PRICE_MASKED_TEXT, PRICE_MASKED_TEXT]);
    expect(cells(wrapper, '数量')).toEqual(['120', '80']);
    expect(cells(wrapper, '产品名称')).toEqual(['鸡腿', '鸡翅']);
  });

  it('有价格权限: 金额原值显示, 没有「按权限不显示」', async () => {
    const wrapper = await parseLarge({
      previewData: [{ 产品名称: '鸡腿', 数量: 120, 销售额: 3200.5 }, { 产品名称: '鸡翅', 数量: 80, 销售额: 1800 }],
    });
    expect(cells(wrapper, '销售额')).toEqual(['3200.5', '1800']);
    expect(wrapper.html()).not.toContain(PRICE_MASKED_TEXT);
  });
});
