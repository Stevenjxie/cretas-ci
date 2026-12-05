import { defineComponent, reactive } from 'vue';
import { flushPromises, shallowMount } from '@vue/test-utils';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import Sales from '../SalesOwnerWorkdesk.vue';
import Purchase from '../PurchaserWorkdesk.vue';
import Inventory from '../WarehouseKeeperWorkdesk.vue';
import Finance from '../FinanceManagerWorkdesk.vue';
import Production from '../ProductionManagerWorkdesk.vue';
import QualityManager from '../QualityManagerWorkdesk.vue';
import QualityChief from '../QualityChiefWorkdesk.vue';

const api = vi.hoisted(() => ({ post: vi.fn(), get: vi.fn() }));
const auth = reactive({ factoryId: 'FACTORY_A', factoryName: '测试企业', user: { id: 43 }, currentRole: '' });
vi.mock('@/api/request', () => ({ default: api }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({ push: vi.fn(), replace: vi.fn() }) }));
const Frame = defineComponent({ name: 'DigitalEmployeeFrame', template: '<div><slot /></div>' });
const Conversation = defineComponent({ name: 'DigitalEmployeeConversation', props: ['response'], emits: ['send', 'retry', 'reset'], template: '<div data-conversation>{{ response }}<slot name="action" /></div>' });
const Button = defineComponent({ template: '<button><slot /></button>' });
const Card = defineComponent({ template: '<section><slot name="header" /><slot /></section>' });
const Dialog = defineComponent({
  props: ['modelValue'],
  template: '<section v-if="modelValue"><slot /><slot name="footer" /></section>',
});
const DatePicker = defineComponent({
  props: ['modelValue'],
  emits: ['update:modelValue'],
  template: '<input type="date" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
});
const mountPage = (component: typeof Sales, extra = {}) => shallowMount(component, {
  props: { digitalEmployee: true, employeeNavigationPending: true, ...extra },
  global: {
    stubs: {
      DigitalEmployeeFrame: Frame, DigitalEmployeeConversation: Conversation, UButton: Button,
      ElButton: Button, ElCard: Card, ElDialog: Dialog, ElDatePicker: DatePicker,
      ElTable: defineComponent({ template: '<div />' }), ElTableColumn: defineComponent({ template: '<div />' }),
    },
  },
});

const workdesks = [
  { role: 'sales', component: Sales },
  { role: 'warehouse', component: Inventory },
  { role: 'purchase', component: Purchase },
] as const;
const questions = ['上个月经营利润怎么样', '现在还有什么待收', '昨天有哪些已经入库',
  '查低库存预警', '低库存预警字段是什么意思', '上个月销售'];

describe('sales/purchase/inventory digital specialist identities', () => {
  it.each(workdesks.flatMap(page => questions.map(question => ({ ...page, question }))))(
    '$role sends a single READ turn without local checks for $question',
    async ({ role, component, question }) => {
      auth.currentRole = role;
      const wrapper = mountPage(component, { employeeNavigationPending: false, wholesaleMode: true });
      await flushPromises();
      api.post.mockClear();
      api.get.mockClear();

      wrapper.findComponent(Conversation).vm.$emit('send', question);
      await flushPromises();

      expect(api.post.mock.calls).toEqual([['/FACTORY_A/ai-intents/execute', {
        userInput: question, mode: 'READ', sessionId: expect.any(String), contractVersion: 1, sourceScope: 'system',
      }]]);
      expect(api.get).not.toHaveBeenCalled();
      expect(wrapper.findComponent(Conversation).props('response')).toBe('当前企业结果');
    },
  );

  it.each(workdesks)('$role treats a write sentence as one READ turn and displays the refusal', async ({ component }) => {
    const wrapper = mountPage(component, { employeeNavigationPending: false, wholesaleMode: true });
    await flushPromises();
    api.post.mockClear();
    api.post.mockResolvedValueOnce({ data: { status: 'READ_MODE_WRITE_BLOCKED' } });
    wrapper.findComponent(Conversation).vm.$emit('send', '现在替我创建采购单');
    await flushPromises();
    expect(api.post.mock.calls).toHaveLength(1);
    expect(api.post.mock.calls[0][1]).toMatchObject({ mode: 'READ', userInput: '现在替我创建采购单' });
    expect(wrapper.findComponent(Conversation).props('response')).toContain('请从下方业务入口继续');
  });

  it('runs the explicit low stock intent from the stock check control', async () => {
    const wrapper = mountPage(Purchase, { employeeNavigationPending: false, wholesaleMode: true });
    await flushPromises();
    api.post.mockClear();
    api.get.mockClear();
    await wrapper.get('[data-testid="workdesk-low-stock-check"]').trigger('click');
    await flushPromises();
    expect(api.post.mock.calls).toEqual([['/FACTORY_A/ai-intents/execute', {
      userInput: '查询低库存预警', intentCode: 'MATERIAL_LOW_STOCK_ALERT', mode: 'READ', sessionId: expect.any(String),
    }]]);
    expect(api.get).not.toHaveBeenCalled();
  });

  it.each([
    { component: Sales, path: '/sales/orders', label: '交给销售单办理' },
    { component: Purchase, path: '/procurement/orders', label: '交给采购单办理' },
    { component: Inventory, path: '/warehouse/materials', label: '到入库任务办理' },
  ])('shows the $label action only with write permission', async ({ component, path, label }) => {
    const wrapper = mountPage(component, { employeeNavigationPending: false, wholesaleMode: true, employeePaths: [path] });
    await flushPromises();
    expect(wrapper.text()).not.toContain(label);
    await wrapper.setProps({ employeeCanWrite: true });
    await flushPromises();
    expect(wrapper.text()).toContain(label);
  });

  it('uses a selected delivery date only when submitting the native shipment form', async () => {
    const wrapper = mountPage(Sales, { employeeNavigationPending: false, employeeCanWrite: true });
    await flushPromises();
    const vm = wrapper.vm as unknown as { openShipmentDialog(order: Record<string, unknown>): void };
    vm.openShipmentDialog({ salesOrderId: 'SO-1', orderNumber: 'TEST-SO', items: [{ salesOrderItemId: 'ITEM-1', pendingQuantity: 2 }] });
    await flushPromises();
    api.post.mockClear();
    await wrapper.get('[data-testid="sprint10-delivery-date-picker"]').setValue('2026-11-27');
    expect(api.post).not.toHaveBeenCalled();
    await wrapper.get('[data-testid="sprint10-shipment-submit-btn"]').trigger('click');
    await flushPromises();
    expect(api.post.mock.calls).toHaveLength(1);
    expect(api.post.mock.calls[0][1]).toMatchObject({
      intentCode: 'SHIPMENT_CONFIRM_CREATE', parameters: { salesOrderId: 'SO-1', deliveryDate: '2026-11-27' },
    });
  });

  it('renders customers from the nested skill response while keeping WeChat behind write permission', async () => {
    const wrapper = mountPage(Sales, { employeeNavigationPending: false });
    await flushPromises();
    const response = { data: { status: 'SUCCESS', resultData: {
      customer_priority_query: { success: true, data: { data: { customers: [{ customerId: 'C-1', customerName: '客户甲' }] } } },
    } } };
    api.post.mockResolvedValueOnce(response);
    wrapper.findComponent(Conversation).vm.$emit('send', '今天哪些客户该跟进？');
    await flushPromises();
    expect(wrapper.text()).toContain('客户甲');
    expect(wrapper.text()).not.toContain('补录微信');
    await wrapper.setProps({ employeeCanWrite: true });
    await flushPromises();
    api.post.mockResolvedValueOnce(response);
    wrapper.findComponent(Conversation).vm.$emit('send', '今天哪些客户该跟进？');
    await flushPromises();
    expect(wrapper.text()).toContain('客户甲');
    expect(wrapper.text()).toContain('补录微信');
    wrapper.unmount();
  });

  it('keeps the native WeChat control behind write permission and preview behind a click', async () => {
    const wrapper = mountPage(Sales, { employeeNavigationPending: false });
    await flushPromises();
    const response = { data: { status: 'SUCCESS', resultData: {
      customer_priority_query: { data: { customers: [{ customerId: 'C-1', customerName: '客户' }] } },
    } } };
    api.post.mockResolvedValueOnce(response);
    wrapper.findComponent(Conversation).vm.$emit('send', '查要跟进的客户');
    await flushPromises();
    expect(wrapper.findAll('button').some(button => button.text() === '补录微信')).toBe(false);

    await wrapper.setProps({ employeeCanWrite: true });
    await flushPromises();
    api.post.mockResolvedValueOnce(response);
    wrapper.findComponent(Conversation).vm.$emit('send', '查要跟进的客户');
    await flushPromises();
    api.post.mockClear();
    const open = wrapper.findAll('button').find(button => button.text() === '补录微信');
    expect(open).toBeDefined();
    await open!.trigger('click');
    expect(api.post).not.toHaveBeenCalled();
    const vm = wrapper.vm as unknown as { wechatDialog: { form: { messageContent: string } } };
    vm.wechatDialog.form.messageContent = '测试联系内容';
    await flushPromises();
    await wrapper.findAll('button').find(button => button.text() === '预览')!.trigger('click');
    expect(api.post.mock.calls).toHaveLength(1);
    expect(api.post.mock.calls[0][1]).toMatchObject({
      intentCode: 'WECHAT_CREATE', preview: true, parameters: { customerId: 'C-1', messageContent: '测试联系内容' },
    });
  });

  it('keeps procurement busy until the supplementary forecast finishes, preventing mixed query rounds', async () => {
    let finishForecast!: (value: unknown) => void;
    api.post.mockImplementation((_path, body) => body.intentCode === 'SALES_FORECAST_7DAY'
      ? new Promise(resolve => { finishForecast = resolve; })
      : Promise.resolve({ data: { status: 'SUCCESS', resultData: { warnings: [] } } }));
    const wrapper = mountPage(Purchase, { employeeNavigationPending: false, wholesaleMode: false });
    await flushPromises();
    const vm = wrapper.vm as unknown as { loading: boolean; forecastRows: unknown[] };
    expect(vm.loading).toBe(true);
    const count = api.post.mock.calls.length;
    wrapper.findComponent(Conversation).vm.$emit('send', '第二轮采购问题'); await flushPromises();
    expect(api.post.mock.calls).toHaveLength(count);
    finishForecast({ data: { status: 'SUCCESS', resultData: { forecasts: [{ productTypeId: 'MAT', predicted7DayDemand: 5 }] } } });
    await flushPromises();
    expect(vm.loading).toBe(false);
    expect(vm.forecastRows).toHaveLength(1);
    wrapper.unmount();
  });
  it.each([
    [Sales, ['SPRINT10_SHIPMENT_PENDING_TODAY']],
    [Purchase, ['SALES_FORECAST_7DAY']],
    [Inventory, ['MATERIAL_TODAY_RECEIVING_QUERY', 'MATERIAL_DISPOSAL_RECOMMENDATION', 'RECEIVE_QUALITY_CHECK_TODAY']],
  ] as const)('retains the ordinary factory native daily queries in the digital presentation', async (component, intents) => {
    const wrapper = mountPage(component, { employeeNavigationPending: false, wholesaleMode: false }); await flushPromises();
    for (const intentCode of intents) expect(api.post.mock.calls.some(([, body]) => body.intentCode === intentCode && body.mode === 'READ')).toBe(true);
    expect(api.post.mock.calls.some(([, body]) => ['DAILY_CUSTOMER_FOLLOWUP', 'PURCHASER_WEEKLY_PLAN'].includes(body.intentCode))).toBe(false);
    wrapper.unmount();
  });
  it('retains ordinary factory purchase forecasts and material price history values', async () => {
    api.post.mockImplementation((_path, body) => Promise.resolve({ data: { status: 'SUCCESS', resultData:
      body.userInput === '查询低库存预警' ? { warnings: [{ materialTypeId: 'MAT', materialName: '物料', currentStock: 2 }] }
        : body.intentCode === 'SALES_FORECAST_7DAY' ? { forecasts: [{ productTypeId: 'MAT', predicted7DayDemand: 5 }] }
          : body.intentCode === 'PRICE_HISTORY_QUERY' ? { monthlyPrices: [{ yearMonth: '2026-11', weightedAvgPrice: 8 }] } : {},
    } }));
    const wrapper = mountPage(Purchase, { employeeNavigationPending: false, wholesaleMode: false }); await flushPromises();
    const vm = wrapper.vm as unknown as { forecastByMaterial: Record<string, number>; priceTrendByMaterial: Record<string, unknown[]> };
    expect(vm.forecastByMaterial.MAT).toBe(5);
    expect(vm.priceTrendByMaterial.MAT).toEqual([{ yearMonth: '2026-11', weightedAvgPrice: 8 }]);
    wrapper.unmount();
  });
  it.each([Sales, Purchase, Inventory, Finance, Production, QualityManager, QualityChief])('does not dispatch a question while navigation identity is pending', async (component) => {
    const wrapper = mountPage(component);
    await flushPromises();
    wrapper.findComponent(Conversation).vm.$emit('send', '查询当前业务');
    await flushPromises();
    expect(api.post).not.toHaveBeenCalled();
    expect(api.get).not.toHaveBeenCalled();
    wrapper.unmount();
  });
  it.each([
    [Sales, ['previewWechatCreate', 'executeWechatCreate', 'previewOpportunityTransition', 'executeOpportunityTransition', 'submitShipment']],
    [Inventory, ['previewReceive', 'executeReceive', 'previewConfirmReceive', 'executeConfirmReceive', 'generateScanTask']],
  ] as const)('does not dispatch native writes from readonly handlers', async (component, methods) => {
    const wrapper = mountPage(component, { employeeCanWrite: false, employeeNavigationPending: false }); await flushPromises();
    api.post.mockClear();
    for (const method of methods) await (wrapper.vm as unknown as Record<string, () => Promise<void>>)[method]();
    expect(api.post).not.toHaveBeenCalled();
    wrapper.unmount();
  });
  beforeEach(() => {
    auth.factoryId = 'FACTORY_A'; auth.user = { id: 43 }; auth.currentRole = '';
    api.post.mockReset().mockResolvedValue({ data: { status: 'SUCCESS', formattedText: '当前企业结果', resultData: { warnings: [] } } });
    api.get.mockReset().mockResolvedValue({ data: [{ id: 'MAT', name: '物料', unit: 'kg', minStock: 10 }] });
  });
  it.each([['sales', Sales], ['purchase', Purchase], ['inventory', Inventory]] as const)('%s does not publish a delayed response after factory/actor switch', async (_role, component) => {
    const wrapper = mountPage(component);
    await flushPromises();
    expect(api.post).not.toHaveBeenCalled();
    await wrapper.setProps({ employeeNavigationPending: false });
    await flushPromises();
    let resolveOld!: (value: unknown) => void;
    api.post.mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve; }));
    wrapper.findComponent(Conversation).vm.$emit('send', '查询当前业务记录');
    await flushPromises();
    await wrapper.setProps({ employeeNavigationPending: true });
    auth.factoryId = 'FACTORY_B'; auth.user = { id: 44 };
    await flushPromises();
    expect(wrapper.findComponent(Conversation).props('response')).toBe('');
    resolveOld({ data: { status: 'SUCCESS', formattedText: '旧企业敏感结果', resultData: {} } });
    await flushPromises();
    expect(wrapper.findComponent(Conversation).props('response')).toBe('');
    await wrapper.setProps({ employeeNavigationPending: false });
    await flushPromises();
    expect(api.post.mock.calls.some(([path, body]) => path === '/FACTORY_B/ai-intents/execute' && body.mode === 'READ')).toBe(true);
    expect(wrapper.text()).not.toContain('旧企业敏感结果');
    wrapper.unmount();
  });

  it('retains the ordinary factory native procurement preview contract without forcing READ', async () => {
    const wrapper = mountPage(Purchase, { employeeCanWrite: true, employeeNavigationPending: false });
    await flushPromises();
    const vm = wrapper.vm as unknown as { openRequisitionDialog(row: Record<string, unknown>): void; previewRequisition(): Promise<void>; requisitionDialog: { visible: boolean } };
    const row = { materialTypeId: 'MAT', materialName: '物料', unit: 'kg', gap: 2, preferredSupplier: { id: 'SUP', name: '供应商' } };
    vm.openRequisitionDialog(row);
    expect(vm.requisitionDialog.visible).toBe(true);
    api.post.mockResolvedValueOnce({ data: { status: 'PREVIEW', resultData: { canDo: true } } });
    await vm.previewRequisition();
    const write = api.post.mock.calls.find(([, body]) => body.intentCode === 'REQUISITION_CREATE');
    expect(write?.[1]).toMatchObject({ intentCode: 'REQUISITION_CREATE', preview: true, parameters: { materialId: 'MAT', quantity: 2 } });
    expect(write?.[1]).not.toHaveProperty('mode', 'READ');
    wrapper.unmount();
    const wholesale = mountPage(Purchase, { employeeCanWrite: true, wholesaleMode: true, employeeNavigationPending: false });
    (wholesale.vm as unknown as typeof vm).openRequisitionDialog(row);
    expect((wholesale.vm as unknown as typeof vm).requisitionDialog.visible).toBe(false);
    wholesale.unmount();
  });
  it.each(['employeeCanWrite', 'employeeNavigationPending', 'wholesaleMode'] as const)('closes an open native dialog and prevents preview after %s changes', async (capability) => {
    const wrapper = mountPage(Purchase, { employeeCanWrite: true, employeeNavigationPending: false }); await flushPromises();
    const vm = wrapper.vm as unknown as { openRequisitionDialog(row: Record<string, unknown>): void; previewRequisition(): Promise<void>; executeRequisition(): Promise<void>; requisitionDialog: { visible: boolean; canSubmit: boolean } };
    vm.openRequisitionDialog({ materialTypeId: 'MAT', materialName: '物料', unit: 'kg', gap: 2 });
    expect(vm.requisitionDialog.visible).toBe(true);
    await wrapper.setProps({ [capability]: capability !== 'employeeCanWrite' });
    await flushPromises(); api.post.mockClear();
    expect(vm.requisitionDialog.visible).toBe(false);
    expect(vm.requisitionDialog.canSubmit).toBe(false);
    await vm.previewRequisition(); await vm.executeRequisition();
    expect(api.post).not.toHaveBeenCalled();
    wrapper.unmount();
  });
});
