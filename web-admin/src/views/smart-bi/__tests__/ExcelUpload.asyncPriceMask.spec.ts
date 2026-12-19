/**
 * B150 选 A (BI-EXCEL-PARSE-1210, 三审 N2): 大文件异步解析的预览行。
 * Python /excel/auto-parse-status 对无价格权限的人把金额列置 null 并列在 maskedColumns。
 * 预览表对这些格显示「按权限不显示」, 不显示空白或 0; 有价格权限时原值照常 (阳性对照)。
 * 真实入口: el-upload on-change → handleUpload → runUploadAndAnalyze (>50MB) → runUploadAsync。
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import type { VueWrapper } from '@vue/test-utils';
import { ElMessage } from 'element-plus';
import viewerStatus from '../../../../../backend/python/tests/fixtures/excel_async_viewer.json';

const HEADERS = ['产品名称', '数量', '销售额'];
const detect = vi.fn();
const status = vi.fn();
const confirmSave = vi.fn();
const analyze = vi.fn();
const upload = vi.fn();
const setOption = vi.fn();

const { uploadPost } = vi.hoisted(() => ({ uploadPost: vi.fn() }));
vi.mock('@/api/smartbi/common', () => ({ request: { post: uploadPost } }));
vi.mock('@/api/smartbi', async () => ({
  uploadAndAnalyze: (...args: unknown[]) => upload(...args),
  enrichSheetAnalysis: (...args: unknown[]) => analyze(...args),
  uploadFileAsync: (await import('@/api/smartbi/upload')).uploadFileAsync,
  pollUploadStatus: (...a: unknown[]) => status(...a),
  confirmUploadAndPersist: (...args: unknown[]) => confirmSave(...args),
  detectTableRegions: (...args: unknown[]) => detect(...args),
}));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canViewPrice: true, canWrite: () => true }),
}));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'F_TEST', user: { factoryUser: { factoryId: 'F_TEST' } } }),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/utils/echarts', () => ({
  default: {
    init: () => ({ setOption, resize: vi.fn(), dispose: vi.fn(), on: vi.fn() }),
    graphic: { LinearGradient: class {} },
  },
}));
vi.mock('@/components/smartbi', () => ({
  KPICard: { template: '<div class="kpi-card-stub" />' },
  AIInsightPanel: { template: '<div class="ai-insight-stub" />' },
}));

import ExcelUpload from '../ExcelUpload.vue';
import { PRICE_MASKED_TEXT } from '@/utils/priceMask';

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
        <slot v-bind="{ row: row, $index: i }">{{ row[prop] }}</slot>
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

beforeEach(() => {
  uploadPost.mockReset().mockResolvedValue({ data: { success: true, uploadId: 91 } });
  status.mockReset();
  confirmSave.mockReset();
  analyze.mockReset().mockResolvedValue({ success: true, aiAnalysis: '已完成' });
  setOption.mockClear();
});

it('uploads the large file and row limit without supplying a factory override', async () => {
  const wrapper = await parseLarge({});
  expect(uploadPost).toHaveBeenCalledTimes(1);
  const [url, body] = uploadPost.mock.calls[0];
  expect(url).toBe('/smartbi-api/api/smartbi/excel/auto-parse-async');
  expect(body).toBeInstanceOf(FormData);
  expect(body.get('file')).toMatchObject({ name: 'big.csv' });
  expect(body.get('max_rows')).toBe('500000');
  expect(body.has('factory_id')).toBe(false);
  expect(body.has('factoryId')).toBe(false);
  expect(status.mock.calls[0]?.[0]).toBe(91);
  wrapper.unmount();
});

async function confirmPreview() {
  upload.mockResolvedValue({
    success: true, requiresConfirmation: true, uploadId: 73,
    parseResult: { headers: ['数量'], row_count: 300, preview_data: [{ 数量: 3 }] },
  });
  const wrapper = mount(ExcelUpload, { global: { stubs, directives: { loading: () => undefined } } });
  const raw = new File(['数量\n3'], 'units.csv', { type: 'text/csv' });
  await wrapper.findComponent(UploadStub).props('onChange')({ name: raw.name, raw });
  await flushPromises();
  const click = (text: string) => wrapper.findAll('button').find(b => b.text() === text)!.trigger('click');
  await click('全部确认');
  expect(analyze).not.toHaveBeenCalled();
  await click('查看分析结果');
  await flushPromises();
  expect(analyze.mock.calls[0]?.[0]).toBe(73);
  expect(confirmSave).not.toHaveBeenCalled();
  return { wrapper, click };
}

it('renders the persisted sheet chart and AI answer after confirmation', async () => {
  const config = { series: [{ type: 'bar', data: [3, 6] }] };
  analyze.mockResolvedValue({ success: true, aiAnalysis: '数量翻倍', charts: [{ title: '数量变化', chartType: 'bar', config }] });
  const { wrapper } = await confirmPreview();
  expect(wrapper.get('.analysis-result').isVisible()).toBe(true);
  expect(wrapper.get('.answer-content').text()).toBe('数量翻倍');
  expect(wrapper.get('.chart-title').text()).toBe('数量变化');
  expect(setOption).toHaveBeenCalledWith(config);
  expect(wrapper.get('.sheet-info').text()).toContain('300');
  wrapper.unmount();
});

it('ignores repeated clicks and a late result after resetting the upload', async () => {
  let finish!: (result: unknown) => void;
  analyze.mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
  const { wrapper, click } = await confirmPreview();
  await click('查看分析结果');
  expect(analyze).toHaveBeenCalledTimes(1);
  await click('重新上传');
  finish({ success: true, aiAnalysis: '旧文件' });
  await flushPromises();
  expect(wrapper.get('.analysis-result').isVisible()).toBe(false);
  expect(wrapper.text()).not.toContain('旧文件');
  wrapper.unmount();
});

it('allows a failed analysis to retry and displays no_chart without an empty AI prompt', async () => {
  analyze.mockResolvedValueOnce({ success: false, error: '读取失败' })
    .mockResolvedValueOnce({ success: true, chartNotice: '这组数据不适合画图' });
  const { wrapper, click } = await confirmPreview();
  expect(wrapper.get('.analysis-result').isVisible()).toBe(false);
  await click('查看分析结果');
  await flushPromises();
  expect(wrapper.get('.sheet-info').text()).toContain('这组数据不适合画图');
  expect(wrapper.find('.no-analysis').exists()).toBe(false);
  expect(setOption).not.toHaveBeenCalled();
  wrapper.unmount();
});

describe('ExcelUpload 异步解析预览: 按价格权限遮盖', () => {
  it('真实 Python COMPLETED 响应进入预览，保留日期和带数字的产品名称', async () => {
    const error = vi.spyOn(ElMessage, 'error');
    const wrapper = await parseLarge(viewerStatus);
    try {
      expect(status).toHaveBeenCalledWith(viewerStatus.uploadId, expect.any(Object));
      expect(error).not.toHaveBeenCalled();
      expect(wrapper.get('.preview-table').isVisible()).toBe(true);
      expect(cells(wrapper, '日期')).toEqual(['2026-12-01', '2026-12-02', '2026-12-03']);
      expect(cells(wrapper, '产品名称')).toEqual(['QA-STAGE-1213-1', 'QA-STAGE-1213-2', 'QA-STAGE-1213-3']);
      expect(cells(wrapper, '销售数量')).toEqual(['10', '20', '30']);
      for (const name of ['销售收入', '销售成本']) {
        expect(cells(wrapper, name)).toEqual(Array(3).fill(PRICE_MASKED_TEXT));
      }
    } finally {
      error.mockRestore();
      wrapper.unmount();
    }
  });

  it('保留部分遮蔽列的可见值', async () => {
    const wrapper = await parseLarge({
      previewData: [{ 产品名称: '鸡腿', 数量: 120, 销售额: null }, { 产品名称: null, 数量: 80, 销售额: null }],
      maskedColumns: ['产品名称', '销售额'], priceRestricted: true,
    });
    expect(cells(wrapper, '产品名称')).toEqual(['鸡腿', PRICE_MASKED_TEXT]);
    wrapper.unmount();
  });

  it('无价格权限: 遮盖列每格「按权限不显示」, 不是空白或 0; 数量与产品照常', async () => {
    const wrapper = await parseLarge({
      previewData: [{ 产品名称: '鸡腿', 数量: 120, 销售额: null }, { 产品名称: '鸡翅', 数量: 80, 销售额: null }],
      maskedColumns: ['销售额'], priceRestricted: true,
    });
    expect(status).toHaveBeenCalledTimes(1);
    expect(cells(wrapper, '销售额')).toEqual([PRICE_MASKED_TEXT, PRICE_MASKED_TEXT]);
    expect(cells(wrapper, '数量')).toEqual(['120', '80']);
    expect(cells(wrapper, '产品名称')).toEqual(['鸡腿', '鸡翅']);
    const fields = wrapper.findAllComponents(TableColumnStub).find(col => col.props('label') === '字段名');
    expect(fields?.findAll('.col-cell').map(cell => cell.text())).toEqual(['产品名称', '数量']);
  });

  it('有价格权限: 金额原值显示, 没有「按权限不显示」', async () => {
    const wrapper = await parseLarge({
      previewData: [{ 产品名称: '鸡腿', 数量: 120, 销售额: 3200.5 }, { 产品名称: '鸡翅', 数量: 80, 销售额: 1800 }],
    });
    expect(cells(wrapper, '销售额')).toEqual(['3200.5', '1800']);
    expect(wrapper.html()).not.toContain(PRICE_MASKED_TEXT);
  });

  it('等待明确保存成功，重试沿用同一个已持久化上传', async () => {
    const wrapper = await parseLarge({
      previewData: [{ 产品名称: '鸡腿', 数量: 120, 销售额: null }],
      maskedColumns: ['销售额'], priceRestricted: true,
    });
    const button = (name: string) => wrapper.findAll('button').find(item => item.text() === name)!;
    await button('全部确认').trigger('click');
    await button('查看分析结果').trigger('click');
    await flushPromises();
    expect(analyze.mock.calls[0]?.[0]).toBe(91);
    const save = button('保存分析结果');
    const complete = wrapper.get('.save-result');

    let settle: (value: unknown) => void = () => undefined;
    confirmSave.mockReturnValueOnce(new Promise(resolve => { settle = resolve; }));
    await save.trigger('click');
    await save.trigger('click');
    expect(confirmSave).toHaveBeenCalledTimes(1);
    settle(undefined);
    await flushPromises();
    expect(complete.isVisible()).toBe(false);
    expect(save.isVisible()).toBe(true);

    confirmSave.mockResolvedValueOnce({ success: false, message: '保存失败' });
    await save.trigger('click');
    await flushPromises();
    expect(complete.isVisible()).toBe(false);

    confirmSave.mockResolvedValueOnce({ success: true });
    await save.trigger('click');
    await flushPromises();
    expect(complete.isVisible()).toBe(true);
    expect(confirmSave.mock.calls).toHaveLength(3);
    for (const [request] of confirmSave.mock.calls) {
      expect(request).toMatchObject({ uploadId: 91 });
    }
  });
});

describe('detect-regions preview', () => {
  // B715 region-final.json plus a second region to open the selection dialog.
  const original = {
    "index": 0,
    "startRow": 0,
    "endRow": 3,
    "headerRow": 0,
    "previewCols": [
      "日期",
      "产品名称",
      "销售数量",
      "销售收入",
      "销售成本"
    ],
    "sampleRows": 3,
    "previewData": [
      [
        "2026-12-01",
        "QA-STAGE-1213-1",
        "10",
        null,
        null
      ],
      [
        "2026-12-02",
        "鸡翅",
        "20",
        null,
        null
      ],
      [
        "2026-12-03",
        "QA-STAGE-1213-3",
        "30",
        null,
        null
      ]
    ],
    "maskedColumns": [
      "销售收入",
      "销售成本"
    ]
  };
  async function preview(first = original) {
    const shifted = {
      ...original, index: 1, startRow: 5, headerRow: 5, endRow: 8,
      previewCols: ['  ', ...original.previewCols, 'A', 'B', 'C', 'D'],
      previewData: original.previewData.map(row => ['X', ...row, 'a', 'b', 'c', 'd']),
    };
    detect.mockResolvedValueOnce({ success: true, totalRegions: 2, regions: [first, shifted] });
    const wrapper = mount(ExcelUpload, { global: { stubs, directives: { loading: () => undefined } } });
    const raw = new File(['x'], 'regions.xlsx');
    await wrapper.findComponent(UploadStub).props('onChange')({ name: raw.name, raw });
    await flushPromises();
    expect(detect).toHaveBeenCalledWith(raw);
    const cards = wrapper.findAll('.region-card');
    expect(cards).toHaveLength(2);
    return { wrapper, cards };
  }

  it('renders visible cells in a partially masked region column', async () => {
    const { wrapper, cards } = await preview({
      ...original, maskedColumns: [...original.maskedColumns, '产品名称'],
      previewData: original.previewData.map((row, i) => i === 1 ? [row[0], null, ...row.slice(2)] : row),
    });
    expect(cards[0].findAll('.col-stub')[1].findAll('.col-cell').map(c => c.text()))
      .toEqual(['QA-STAGE-1213-1', PRICE_MASKED_TEXT, 'QA-STAGE-1213-3']);
    wrapper.unmount();
  });

  it('renders each restricted cell including after a blank header', async () => {
    const { wrapper, cards } = await preview();
    const values = cards.map(card => card.findAll('.col-stub').map(col => col.findAll('.col-cell').map(c => c.text())));
    console.log('B724 mounted', JSON.stringify(cards.map((card, i) => ({
      meta: card.get('.region-meta').text(), columns: card.get('.region-cols').text(), values: values[i],
    }))));
    const hidden = Array(3).fill(PRICE_MASKED_TEXT);
    for (const cols of values) {
      expect(cols.slice(-3)).toEqual([['10', '20', '30'], hidden, hidden]);
    }
    wrapper.unmount();
  });

  it('counts named headers only and preserves the blank column position', async () => {
    const { wrapper, cards } = await preview();
    const card = cards[1];
    expect(card.get('.region-meta').text()).toContain('9 列');
    expect(card.get('.region-cols-more').text()).toContain('9 列');
    expect(card.get('.el-tag').text()).toBe('列 1');
    expect(card.get('.col-stub').attributes('data-label')).toBe('列 1');
    expect(card.get('.col-cell').text()).toBe('X');
    wrapper.unmount();
  });
});
