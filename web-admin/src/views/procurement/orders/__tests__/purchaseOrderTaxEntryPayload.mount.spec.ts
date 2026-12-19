/**
 * PROTO-DEMO-PO-TAX (2026-11-18, F006 PO-20261118-0001): 新建采购单录「含税单价」与税率,
 * 保存的 unit_price 必须是【未税】单价, 改税率要重算, 表单合计三个数对得上。
 *
 * 挂载**真实的** list.vue, 走模板上的真实接线 (el-input-number / el-select 的 update:modelValue
 * → onTaxIncludedPriceEdited / onTaxRateEdited → handleCreate 载荷), ⛔ 不只测纯函数。
 *
 * 样本按 prod 原样: 物料「演示·250g食品盒」单位「个」, 供应关系默认价 0.65, 原料档案**没配税率**
 * (raw_material_types.tax_rate IS NULL) —— 所以用户先录含税价、后选税率, 正是本单的录入顺序。
 */
import { flushPromises, shallowMount } from '@vue/test-utils';
import { defineComponent, h, reactive } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';

const harness = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  listSupplierMaterials: vi.fn(),
  listSupplierPurchaseSpecs: vi.fn(),
  message: vi.fn(),
  warning: vi.fn(),
  confirm: vi.fn(),
}));

const route = reactive({ path: '/procurement/orders', fullPath: '/procurement/orders', query: {} as Record<string, unknown> });

vi.mock('vue-router', () => ({
  useRoute: () => route,
  useRouter: () => ({
    push: vi.fn(),
    replace: vi.fn().mockResolvedValue(undefined),
    resolve: () => ({ href: '/procurement/suppliers' }),
  }),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canWrite: () => true, canRead: () => true, hasPermission: () => true }),
}));
vi.mock('@/api/request', () => ({
  get: (...args: unknown[]) => harness.get(...args),
  post: (...args: unknown[]) => harness.post(...args),
  put: (...args: unknown[]) => harness.put(...args),
  default: {
    get: (...args: unknown[]) => harness.get(...args),
    post: (...args: unknown[]) => harness.post(...args),
  },
}));
vi.mock('@/api/supplierManagement', () => ({
  listSupplierMaterials: (...args: unknown[]) => harness.listSupplierMaterials(...args),
  listSupplierPurchaseSpecs: (...args: unknown[]) => harness.listSupplierPurchaseSpecs(...args),
}));
vi.mock('element-plus', () => ({
  ElMessage: Object.assign((...a: unknown[]) => harness.message(...a), {
    success: vi.fn(), warning: (...a: unknown[]) => harness.warning(...a), error: vi.fn(), info: vi.fn(),
  }),
  ElMessageBox: { confirm: (...args: unknown[]) => harness.confirm(...args) },
}));

import PurchaseOrderList from '../list.vue';

interface FormItem {
  supplierMaterialId?: string;
  quantity: number | null;
  unitPrice: number | null;
  taxIncludedUnitPrice: number | null;
  priceSource?: string | null;
  taxRate?: number | null;
}

vi.mock('@/components/compat/messages', async () => {
  const { ElMessage, ElMessageBox } = await import('element-plus');
  return { useCompatMessages: () => ({ ElMessage, ElMessageBox }) };
});
interface Vm {
  openCreateDialog: () => void;
  onSupplierChange: () => Promise<void>;
  handleCreate: () => Promise<void>;
  form: { supplierId: string; expectedDeliveryDate: string; items: FormItem[] };
}

const PassThrough = (name: string) => defineComponent({
  name,
  setup(_props, { slots }) {
    return () => h('div', slots.default?.());
  },
});
// el-table-column 的 `#default="{ row }"` 在自动 stub 下会以 undefined 调用并崩溃 —— 列表表格本测不关心, 不渲染列体。
const ElTableColumnStub = defineComponent({ name: 'ElTableColumn', setup: () => () => h('div') });
// 表单控件: 只保留 placeholder / modelValue, 测试通过 $emit('update:modelValue') 走模板上真实的
// v-model + @update:model-value 接线 (与 Element Plus 用户输入时发出的事件同名)。
const InputStub = (name: string) => defineComponent({
  name,
  props: { placeholder: { type: String, default: '' }, modelValue: { type: null, default: null } },
  emits: ['update:modelValue', 'change'],
  setup(_props, { slots }) {
    return () => h('div', slots.default?.());
  },
});
const DialogStub = defineComponent({
  name: 'ElDialog',
  props: { modelValue: { type: Boolean, default: false } },
  setup(props, { slots }) {
    return () => (props.modelValue ? h('div', { 'data-stub': 'dialog' }, slots.default?.()) : null);
  },
});

const SUPPLIER = { id: 'sup-box', name: '演示·包材供应商', shortName: '', isActive: true };
const BOX_RELATION = {
  id: 'rel-box', materialTypeId: 'mat-box', materialName: '演示·250g食品盒',
  purchaseUnit: '个', baseUnit: '个', defaultPurchasePrice: 0.65, active: true,
};

function routeGet(materialTaxRate: string | null = null) {
  harness.get.mockImplementation(async (url: string) => {
    if (url.endsWith('/raw-material-types/active')) {
      return { success: true, data: [{ id: 'mat-box', name: '演示·250g食品盒', unit: '个', taxRate: materialTaxRate }] };
    }
    if (/\/suppliers(\?|$)/.test(url) || url.endsWith('/suppliers/active')) {
      return { success: true, data: { content: [SUPPLIER], totalElements: 1 } };
    }
    return { success: true, data: { content: [], totalElements: 0 } };
  });
}

function mountList() {
  return shallowMount(PurchaseOrderList, {
    global: {
      stubs: {
        ElDialog: DialogStub,
        CompatDialog: DialogStub,
        ElTableColumn: ElTableColumnStub,
        CompatSelect: InputStub('CompatSelect'),
        CompatInputNumber: InputStub('CompatInputNumber'),
        UInput: InputStub('UInput'),
        OrderQuantityField: false,
        ElForm: PassThrough('ElForm'),
        ElFormItem: PassThrough('ElFormItem'),
        ElCard: PassThrough('ElCard'),
        CompatForm: PassThrough('CompatForm'),
        CompatTooltip: PassThrough('CompatTooltip'),
        CompatFormItem: PassThrough('CompatFormItem'),
        UCard: PassThrough('UCard'),
        CanvasAwareWrapper: PassThrough('CanvasAwareWrapper'),
      },
    },
  });
}

type Wrapper = ReturnType<typeof mountList>;

function byPlaceholder(wrapper: Wrapper, name: 'CompatSelect' | 'CompatInputNumber' | 'UInput', placeholder: string) {
  const found = wrapper.findAllComponents({ name }).filter((c) => c.props('placeholder') === placeholder);
  // 阳性对照: 找不到控件时下面所有断言都在守空气。
  expect(found, `找不到 placeholder=「${placeholder}」的 ${name}`).toHaveLength(1);
  return found[0];
}

async function openWithBoxLine(wrapper: Wrapper): Promise<Vm> {
  const vm = wrapper.vm as unknown as Vm;
  vm.openCreateDialog();
  await flushPromises();
  vm.form.supplierId = SUPPLIER.id;
  await vm.onSupplierChange();
  await flushPromises();
  const relationSelect = byPlaceholder(wrapper, 'CompatSelect', '选择该供应商的原料 (支持拼音)');
  relationSelect.vm.$emit('update:modelValue', 'rel-box');
  relationSelect.vm.$emit('change', 'rel-box');
  await flushPromises();
  vm.form.items[0].quantity = 10;
  await flushPromises();
  return vm;
}

async function typeTaxIncludedPrice(wrapper: Wrapper, value: number | null) {
  byPlaceholder(wrapper, 'CompatInputNumber', '未配置含税采购价').vm.$emit('update:modelValue', value);
  await flushPromises();
}

async function pickTaxRate(wrapper: Wrapper, value: number | string) {
  const input = document.createElement('input');
  input.value = String(value);
  byPlaceholder(wrapper, 'UInput', '请选择税率').vm.$emit('change', { target: input });
  await flushPromises();
}

function formTotals(wrapper: Wrapper) {
  return {
    untaxed: wrapper.find('[data-testid="po-form-untaxed"]').text(),
    tax: wrapper.find('[data-testid="po-form-tax"]').text(),
    taxIncluded: wrapper.find('[data-testid="po-form-tax-included"]').text(),
  };
}

function purchaseCreates() {
  return harness.post.mock.calls.filter(([path]) => path === '/F006/purchase/orders');
}

describe('PROTO-DEMO-PO-TAX 采购单录入含税单价 → 提交载荷 (挂载真实 list.vue)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    harness.confirm.mockReset();
    harness.confirm.mockResolvedValue('confirm');
    route.query = {};
    routeGet();
    harness.listSupplierMaterials.mockResolvedValue([BOX_RELATION]);
    harness.listSupplierPurchaseSpecs.mockResolvedValue([]);
    harness.post.mockResolvedValue({ success: true, data: { id: 'po-new' } });
  });

  it.each([
    ['SUPPLIER_RELATION', 0.65, 0.71],
    ['SUPPLIER_SPEC', 10, 10.9],
    ['MANUAL', 20, 21.8],
  ] as const)('补选税率、切换报价和清空手改价后按 %s 回显并提交', async (priceSource, unitPrice, gross) => {
    harness.listSupplierPurchaseSpecs.mockResolvedValue(priceSource === 'SUPPLIER_RELATION' ? [] : [{
      id: 'spec-box', name: '整箱', purchasePackageUnit: '箱', inventoryBaseUnit: '个',
      factor: 20, quotedPrice: 10, active: true,
    }]);
    const wrapper = mountList();
    const vm = await openWithBoxLine(wrapper);
    const line = vm.form.items[0];
    expect(line).toMatchObject({ unitPrice: 0.65, priceSource: 'SUPPLIER_RELATION' });
    if (priceSource !== 'SUPPLIER_RELATION') {
      const spec = byPlaceholder(wrapper, 'CompatSelect', '选择采购规格');
      spec.vm.$emit('update:modelValue', 'spec-box');
      spec.vm.$emit('change', 'spec-box');
      await flushPromises();
      expect(line).toMatchObject({ unitPrice: 10, priceSource: 'SUPPLIER_SPEC' });
    }
    await pickTaxRate(wrapper, 9);
    if (priceSource === 'MANUAL') {
      await typeTaxIncludedPrice(wrapper, 32.7);
      expect(line).toMatchObject({ priceSource: 'MANUAL', unitPrice: 30 });
      await typeTaxIncludedPrice(wrapper, null);
      expect(line).toMatchObject({ priceSource: 'MISSING', unitPrice: null, taxIncludedUnitPrice: null });
      await vm.handleCreate();
      expect(purchaseCreates()).toHaveLength(0);
      await typeTaxIncludedPrice(wrapper, gross);
    }
    expect(line).toMatchObject({ priceSource, unitPrice });
    expect(byPlaceholder(wrapper, 'CompatInputNumber', '未配置含税采购价').props('modelValue')).toBe(gross);
    await pickTaxRate(wrapper, '');
    await pickTaxRate(wrapper, 9);
    expect(line).toMatchObject({ priceSource, unitPrice, taxIncludedUnitPrice: gross });
    await vm.handleCreate();
    expect(purchaseCreates()).toHaveLength(1);
    expect(purchaseCreates()[0][1]).toMatchObject({ items: [{ priceSource, unitPrice, taxRate: 9 }] });
    wrapper.unmount();
  });

  it('保留负数和不足最小值的输入，在明细行显示错误且不请求；修正后原样提交', async () => {
    const wrapper = mountList();
    const vm = await openWithBoxLine(wrapper);
    await typeTaxIncludedPrice(wrapper, 2);
    await pickTaxRate(wrapper, 9);
    const quantity = wrapper.get<HTMLInputElement>('input[inputmode="decimal"]');
    for (const invalid of ['-5', '0', '0.001']) {
      await quantity.setValue(invalid);
      expect(quantity.element.value).toBe(invalid);
      expect(wrapper.get('[role="alert"]').text()).toContain('0.01');
      await vm.handleCreate();
      expect(purchaseCreates()).toHaveLength(0);
    }
    await quantity.setValue('0,015');
    await vm.handleCreate();
    expect(purchaseCreates()[0][1]).toMatchObject({ items: [{ quantity: 0.015 }] });
    wrapper.unmount();
  });

  it('税率可直接输入小数，超出范围时不请求', async () => {
    const wrapper = mountList();
    const vm = await openWithBoxLine(wrapper);
    await typeTaxIncludedPrice(wrapper, 2);
    await pickTaxRate(wrapper, 101);
    await vm.handleCreate();
    expect(harness.warning).toHaveBeenLastCalledWith(expect.stringContaining('税率必须是 0-100 之间的数字'));
    expect(purchaseCreates()).toHaveLength(0);
    await pickTaxRate(wrapper, '9,75');
    await vm.handleCreate();
    expect(purchaseCreates()[0][1]).toMatchObject({ items: [{ taxRate: 9.75 }] });
    wrapper.unmount();
  });

  it('过去的交货日期允许返回修改，确认后原样提交', async () => {
    const wrapper = mountList();
    const vm = await openWithBoxLine(wrapper);
    await typeTaxIncludedPrice(wrapper, 2);
    await pickTaxRate(wrapper, 9);
    vm.form.expectedDeliveryDate = '2020-01-01';
    harness.confirm.mockRejectedValueOnce(new Error('cancel'));
    await vm.handleCreate();
    expect(harness.confirm).toHaveBeenCalledOnce();
    expect(purchaseCreates()).toHaveLength(0);
    await vm.handleCreate();
    expect(purchaseCreates()[0][1]).toMatchObject({ expectedDeliveryDate: '2020-01-01' });
    wrapper.unmount();
  });

  it('含税 2、税率 9%、数量 10: 提交的 unitPrice 是未税 1.8349, 表单合计 18.35 + 1.65 = 20.00', async () => {
    const wrapper = mountList();
    await flushPromises();
    const vm = await openWithBoxLine(wrapper);
    // 前提: 选完原料, 关系价 0.65 落在未税单价上; 档案没税率 ⇒ 含税价算不出, 不猜。
    expect(vm.form.items[0].unitPrice).toBe(0.65);
    expect(vm.form.items[0].taxIncludedUnitPrice).toBeNull();

    await typeTaxIncludedPrice(wrapper, 2);
    // 税率还没选: 未税价算不出, 不把含税 2 当未税存。
    expect(vm.form.items[0].unitPrice).toBeNull();
    expect(vm.form.items[0].priceSource).toBe('MISSING');

    await pickTaxRate(wrapper, 9);
    expect(vm.form.items[0].taxIncludedUnitPrice).toBe(2);
    expect(vm.form.items[0].unitPrice).toBe(1.8349);
    expect(vm.form.items[0].priceSource).toBe('MANUAL');
    expect(formTotals(wrapper)).toEqual({ untaxed: '18.35', tax: '1.65', taxIncluded: '20.00' });

    await vm.handleCreate();
    await flushPromises();
    const creates = purchaseCreates();
    expect(creates).toHaveLength(1);
    const payload = creates[0][1] as { items: Array<Record<string, unknown>> };
    expect(payload.items).toHaveLength(1);
    expect(payload.items[0]).toMatchObject({ unitPrice: 1.8349, taxRate: 9, quantity: 10, priceUnit: '个' });
    // 含税单价只是界面录入字段, 不进载荷 (后端 unit_price 恒为未税)。
    expect(payload.items[0]).not.toHaveProperty('taxIncludedUnitPrice');
    wrapper.unmount();
  });

  it('改税率 9% → 13%: 含税单价不动, 未税单价/税额/含税合计全部重算, 提交的是新税率下的未税价', async () => {
    const wrapper = mountList();
    await flushPromises();
    const vm = await openWithBoxLine(wrapper);
    await pickTaxRate(wrapper, 9);
    await typeTaxIncludedPrice(wrapper, 2);
    expect(vm.form.items[0].unitPrice).toBe(1.8349);
    expect(formTotals(wrapper)).toEqual({ untaxed: '18.35', tax: '1.65', taxIncluded: '20.00' });

    await pickTaxRate(wrapper, 13);
    expect(vm.form.items[0].taxIncludedUnitPrice).toBe(2);
    expect(vm.form.items[0].unitPrice).toBe(1.7699);
    expect(formTotals(wrapper)).toEqual({ untaxed: '17.70', tax: '2.30', taxIncluded: '20.00' });

    await vm.handleCreate();
    await flushPromises();
    const creates = purchaseCreates();
    expect(creates).toHaveLength(1);
    expect((creates[0][1] as { items: Array<Record<string, unknown>> }).items[0])
      .toMatchObject({ unitPrice: 1.7699, taxRate: 13 });
    wrapper.unmount();
  });

  it('手输 0.13 时等待确认，确认前提交被拦，确认后按 13% 反算并提交', async () => {
    const wrapper = mountList();
    await flushPromises();
    const vm = await openWithBoxLine(wrapper);
    await typeTaxIncludedPrice(wrapper, 2);
    let confirm!: (action: string) => void;
    harness.confirm.mockReturnValueOnce(new Promise<string>((resolve) => { confirm = resolve; }));

    await pickTaxRate(wrapper, '0.13');
    expect(harness.confirm).toHaveBeenCalledWith(
      expect.stringContaining('是否指 13%？'), expect.any(String), expect.any(Object));
    expect(vm.form.items[0].taxRate).toBeNull();
    await vm.handleCreate();
    expect(purchaseCreates()).toHaveLength(0);

    confirm('confirm');
    await flushPromises();
    expect(vm.form.items[0].taxRate).toBe(13);
    await vm.handleCreate();
    expect(harness.post).toHaveBeenCalledWith('/F006/purchase/orders', expect.objectContaining({
      items: [expect.objectContaining({ unitPrice: 1.7699, taxRate: 13 })],
    }));
    wrapper.unmount();
  });

  it('手输 0.13 后取消，保留原税率和未税单价', async () => {
    const wrapper = mountList();
    await flushPromises();
    const vm = await openWithBoxLine(wrapper);
    await pickTaxRate(wrapper, 9);
    await typeTaxIncludedPrice(wrapper, 2);
    harness.confirm.mockRejectedValueOnce('cancel');

    await pickTaxRate(wrapper, '0.13');
    expect(harness.confirm).toHaveBeenCalledTimes(1);
    expect(vm.form.items[0]).toMatchObject({ taxRate: 9, unitPrice: 1.8349 });
    expect(purchaseCreates()).toHaveLength(0);
    wrapper.unmount();
  });

  it.each([false, true])('AI 识别 0.13，用户确认=%s 后才进表单', async (accepted) => {
    const wrapper = mountList();
    await flushPromises();
    const aiEntry = wrapper.findComponent({ name: 'AiEntryDrawer' });
    expect(aiEntry.exists()).toBe(true);
    if (!accepted) harness.confirm.mockRejectedValueOnce('cancel');
    aiEntry.vm.$emit('fill-form', {
      supplierName: SUPPLIER.name,
      items: [{ materialName: BOX_RELATION.materialName, quantity: 10, unit: '个', taxRate: 0.13, unitPrice: 2 }],
    });
    await flushPromises();

    expect(harness.confirm).toHaveBeenCalledWith(
      expect.stringContaining('是否指 13%？'), expect.stringContaining(BOX_RELATION.materialName), expect.any(Object));
    const vm = wrapper.vm as unknown as Vm;
    if (accepted) {
      expect(vm.form.items[0]).toMatchObject({ taxRate: 13, unitPrice: 1.7699 });
      await vm.handleCreate();
      expect(harness.post).toHaveBeenCalledWith('/F006/purchase/orders', expect.objectContaining({
        items: [expect.objectContaining({ unitPrice: 1.7699, taxRate: 13 })],
      }));
    } else {
      expect(vm.form.items[0].taxRate).toBeNull();
      expect(purchaseCreates()).toHaveLength(0);
    }
    wrapper.unmount();
  });

  it('AI 确认的税率与档案不一致时，即使尚无报价也会提示冲突', async () => {
    routeGet('TAX_9');
    const wrapper = mountList();
    await flushPromises();
    wrapper.findComponent({ name: 'AiEntryDrawer' }).vm.$emit('fill-form', {
      supplierName: SUPPLIER.name,
      items: [{ materialName: BOX_RELATION.materialName, quantity: 10, unit: '个', taxRate: 0.13 }],
    });
    await flushPromises();

    expect(harness.confirm).toHaveBeenCalledTimes(1);
    expect(harness.warning).toHaveBeenCalledWith(expect.stringContaining('13% 与原料档案 9% 不同'));
    expect(wrapper.find('[data-stub="dialog"]').exists()).toBe(false);
    expect(purchaseCreates()).toHaveLength(0);
    wrapper.unmount();
  });
});
