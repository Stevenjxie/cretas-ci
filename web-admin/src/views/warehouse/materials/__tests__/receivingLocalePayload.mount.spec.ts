import { afterEach, describe, expect, it, vi } from 'vitest';
import { defineComponent, h } from 'vue';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus, { ElDatePicker, ElInputNumber, ElOption, ElSelect } from 'element-plus';
import { i18n, loadLocaleModule } from '@/i18n';
import type { CustomerMaterialArrivalTask, CustomerSuppliedReceivingTask } from '@/api/purchaseReceive';
import PendingPurchaseReceivingPanel from '../PendingPurchaseReceivingPanel.vue';

const mocks = vi.hoisted(() => ({
  tasks: vi.fn(),
  submit: vi.fn(),
  submitArrival: vi.fn(),
  confirm: vi.fn(),
}));

vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }) }));
vi.mock('@/api/request', () => ({
  get: async () => ({ success: true, data: [{ id: 'M-100', name: 'Sugar', code: 'M100', unit: '箱' }] }),
  post: vi.fn(), put: vi.fn(),
}));
vi.mock('@/api/factoryWarehouse', () => ({
  listWarehouses: async () => ({ success: true, data: [{ id: 'WH1', type: 'RAW', name: 'Stock' }] }),
  WAREHOUSE_TYPE_LABELS: {},
}));
vi.mock('@/api/manufacturer', () => ({ listManufacturers: async () => ({ success: true, data: [] }) }));
vi.mock('@/api/purchaseReceive', () => ({
  getPendingWarehouseReceivingTasks: mocks.tasks,
  createCustomerSuppliedReceipt: mocks.submit,
  createCustomerMaterialArrivalReceipt: mocks.submitArrival,
  getPurchaseInboundDefaultWarehouse: async () => ({ success: true, data: null }),
}));
vi.mock('@/demo/f006NativeBridge', () => ({ useNativeDemoAdapters: vi.fn() }));
vi.mock('element-plus', async (importOriginal) => ({
  ...await importOriginal<typeof import('element-plus')>(),
  ElMessageBox: { confirm: mocks.confirm },
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
}));

const Dialog = defineComponent({
  props: { modelValue: Boolean },
  setup: (props, { slots }) => () => props.modelValue
    ? h('div', [slots.default?.(), slots.footer?.()])
    : null,
});

const task: CustomerSuppliedReceivingTask = {
  taskId: '1000',
  sourceType: 'SALES_ORDER_CUSTOMER_SUPPLIED',
  salesOrderId: '100',
  salesOrderNo: 'SO-100',
  customerId: 'C-100',
  customerName: 'Customer Ltd.',
  status: 'WAITING_RECEIVE',
  statusLabel: 'Waiting',
  activeReceiptCount: 0,
  receiptConflict: false,
  items: [{
    materialTypeId: 'M-100',
    materialName: 'Sugar',
    orderedQuantity: 2,
    receivedQuantity: 0,
    activeDraftAllocatedQuantity: 0,
    remainingReceivableQuantity: 2,
    unit: '箱',
  }],
};

const arrival: CustomerMaterialArrivalTask = {
  taskId: '2000',
  sourceType: 'CUSTOMER_MATERIAL_ARRIVAL',
  sourceId: '200',
  sourceNumber: 'AR-200',
  inboundReason: 'OTHER',
  status: 'OPEN',
  statusLabel: 'Open',
  activeReceiptCount: 0,
  receiptConflict: false,
  items: [],
};

const reasons = [
  ['Il cliente ha insistito per consegnare; tenere in deposito fino al reso', '客户坚持送货，退回前暂存'],
  ['Attendere l’esito del controllo qualità', '等质检判定是否可用'],
  ['Congelato; durata di conservazione rivalutata per merce congelata', '已冷冻，保质期按冷冻品重新核定'],
  ['Tenere in deposito in attesa della sostituzione dal fornitore', '供应商补换货前暂存'],
] as const;

afterEach(() => {
  i18n.global.locale.value = 'zh-CN';
  vi.clearAllMocks();
});

describe('receiving locale and submitted values', () => {
  it.each(reasons.flatMap(([label, reason]) => ([
    ['customer', label, reason],
    ['arrival', label, reason],
  ] as const)))('%s receipt submits the Chinese expiry reason behind %s', async (flow, label, reason) => {
    await loadLocaleModule('warehouse');
    i18n.global.locale.value = 'it-IT';
    const source = flow === 'customer' ? task : arrival;
    const submit = flow === 'customer' ? mocks.submit : mocks.submitArrival;
    const action = flow === 'customer' ? 'Ricevere' : 'Verificare e caricare a magazzino';
    const formId = flow === 'customer' ? 'customerForm' : 'arrivalForm';
    const confirmLabel = flow === 'customer'
      ? 'Confermare il ricevimento del materiale fornito dal cliente'
      : 'Confermare il ricevimento';
    mocks.tasks.mockResolvedValue({ success: true, data: [source] });
    mocks.confirm.mockResolvedValue('confirm');
    submit.mockResolvedValue({ success: true });
    const wrapper = mount(PendingPurchaseReceivingPanel, {
      props: { factoryId: 'F1', canWrite: true },
      global: {
        plugins: [ElementPlus],
        stubs: { ElDialog: Dialog, AttachmentList: true, AttachmentDropZone: true },
      },
    });
    try {
      await flushPromises();
      const receive = wrapper.findAll('button').find(node => node.text() === action);
      expect(receive).toBeDefined();
      await receive!.trigger('click');
      await flushPromises();
      if (flow === 'arrival') {
        const material = wrapper.findAllComponents(ElSelect).find(node => node.findAllComponents(ElOption).some(option => option.props('value') === 'M-100'));
        expect(material).toBeDefined();
        material!.vm.$emit('update:modelValue', 'M-100');
        material!.vm.$emit('change', 'M-100');
        wrapper.getComponent(ElInputNumber).vm.$emit('update:modelValue', 2);
        await flushPromises();
      }
      const date = wrapper.findAllComponents(ElDatePicker).at(-1);
      expect(date).toBeDefined();
      date!.vm.$emit('update:modelValue', '2000-01-01');
      await flushPromises();
      const select = wrapper.findAllComponents(ElSelect).find(node => node.attributes('data-testid') === formId + '-expired-reason');
      expect(select).toBeDefined();
      const option = select!.findAllComponents(ElOption).find(node => node.props('label') === label);
      expect(option, label).toBeDefined();
      select!.vm.$emit('update:modelValue', option!.props('value'));
      await flushPromises();
      const confirm = wrapper.findAll('button').find(node => node.text() === confirmLabel);
      expect(confirm).toBeDefined();
      await confirm!.trigger('click');
      await flushPromises();
      expect(mocks.confirm.mock.calls[0]?.[0]).toContain(label);
      expect(submit).toHaveBeenCalledExactlyOnceWith('F1', source.taskId, expect.objectContaining({
        expiredReason: reason,
        unit: '箱',
      }));
    } finally {
      wrapper.unmount();
    }
  });
});
