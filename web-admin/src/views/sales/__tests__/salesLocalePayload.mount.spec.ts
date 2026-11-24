import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount, shallowMount } from '@vue/test-utils';
import { i18n, loadLocaleModule } from '@/i18n';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import SalesOrders from '../orders/list.vue';
import Customers from '../customers/list.vue';
import ConceptDisambiguationAlert from '@/components/common/ConceptDisambiguationAlert.vue';
import PaymentRequests from '../payment-requests/list.vue';

const io = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), put: vi.fn() }));
vi.mock('@/api/request', () => ({ ...io, del: vi.fn(), default: io }));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'TEST_SALES', currentRole: 'finance_manager', user: { id: 1 } }),
}));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canWrite: () => true, canRead: () => true, canAccess: () => true, canViewPrice: true }),
}));
vi.mock('vue-router', () => ({
  useRoute: () => ({ path: '/sales/orders', query: {} }),
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
}));
vi.mock('@/components/compat/messages', () => ({
  useCompatMessages: () => ({
    ElMessage: Object.assign(vi.fn(), { warning: vi.fn(), success: vi.fn(), error: vi.fn() }),
    ElMessageBox: { confirm: vi.fn() },
  }),
}));

const stubs = {
  ...nuxtPilotStubs,
  UModal: {
    props: ['open', 'title'],
    template: '<section v-if="open" role="dialog" :aria-label="title"><slot name="content" /><slot name="body" /><slot name="footer" /></section>',
  },
  CanvasAwareWrapper: { template: '<div><slot /></div>' },
};

beforeEach(async () => {
  await loadLocaleModule('sales');
  i18n.global.locale.value = 'it-IT';
  io.get.mockReset().mockResolvedValue({ success: true, data: { content: [], totalElements: 0 } });
  io.post.mockReset().mockResolvedValue({ success: true });
  io.put.mockReset().mockResolvedValue({ success: true });
});
afterEach(() => { i18n.global.locale.value = 'zh-CN'; });

const cancelReasons = [
  '客户撤单', '原料缺货', '质量问题', '排程冲突', '价格分歧', '其他',
];
const rejectReasons = [
  '金额不符', '客户信息有误', '缺少凭证', '超出预算', '不符合付款条件',
];
const paymentMethods = ['BANK_TRANSFER', 'CASH', 'WECHAT', 'ALIPAY'];

describe('customer example localization', () => {
  it.each([
    ['zh-CN', '向我们采购的下游买家（如「华东冷链商贸」「南方食品批发」「康乐超市」），用于销售订单 / 应收账款'],
    ['en-US', 'Buyers who purchase from us (e.g. regional cold chain distributor, local food wholesaler, neighborhood supermarket), used for sales orders / accounts receivable'],
    ['it-IT', 'Acquirenti che comprano da noi (ad es. distributore regionale della catena del freddo, grossista alimentare locale, supermercato di quartiere), per ordini di vendita / crediti verso clienti'],
  ])('renders the original or localized example sentence in %s', async (locale, expected) => {
    i18n.global.locale.value = locale;
    const wrapper = shallowMount(Customers, {
      global: {
        stubs: {
          ...stubs,
          ConceptDisambiguationAlert: false,
          UAlert: { template: '<div><span class="alert-title"><slot name="title" /></span><slot name="description" /></div>' },
        },
        directives: { loading: () => {} },
      },
    });
    try {
      await flushPromises();
      expect(wrapper.getComponent(ConceptDisambiguationAlert).get('.alert-title').text()).toContain(expected);
    } finally {
      wrapper.unmount();
    }
  });
});

describe('sales orders locale binding', () => {
  it.each(['BANK_TRANSFER', 'CASH', 'CHECK'])('keeps the quick receipt amount, notes and method %s', async (method) => {
    const wrapper = shallowMount(SalesOrders, { global: { stubs } });
    try {
      const vm = wrapper.vm as unknown as {
        handleQuickPayment: (row: { id: string; customerId: string; orderNumber: string; totalAmount: number }) => Promise<void>;
      };
      await vm.handleQuickPayment({ id: 'SO-7', customerId: 'C-1', orderNumber: 'SO-7', totalAmount: 123.45 });
      await flushPromises();
      const dialog = wrapper.get('[role="dialog"]');
      const option = dialog.get(`option[value="${method}"]`);
      expect(option.text()).not.toMatch(/\p{Script=Han}/u);
      expect(option.text()).not.toBe(method);
      await dialog.get('select').setValue(method);
      const confirm = dialog.findAll('button').find(button => button.text() === 'Confermare l’incasso');
      expect(confirm).toBeDefined();
      await confirm!.trigger('click');
      await flushPromises();
      expect(io.post.mock.calls.filter(([url]) => url.endsWith('/finance/receivable/payment'))).toEqual([
        ['/TEST_SALES/finance/receivable/payment', {
          orderId: 'SO-7', counterpartyId: 'C-1', amount: 123.45, paymentMethod: method, notes: '销售订单 SO-7 收款',
        }],
      ]);
    } finally {
      wrapper.unmount();
    }
  });

  it.each(cancelReasons)('shows an Italian option and preserves cancellation reason %s', async (reason) => {
    const wrapper = shallowMount(SalesOrders, { global: { stubs } });
    try {
      const vm = wrapper.vm as unknown as { openCancelDialog: (ids: string[]) => void };
      vm.openCancelDialog(['SO-7']);
      await flushPromises();
      const dialog = wrapper.get('[role="dialog"]');
      const option = dialog.get(`option[value="${reason}"]`);
      expect(option.text()).not.toMatch(/\p{Script=Han}/u);
      const select = dialog.get('select');
      await select.setValue(reason);
      if (reason === '其他') await dialog.get('textarea').setValue('客户补充说明');
      await dialog.get('button[color="error"]').trigger('click');
      await flushPromises();
      expect(io.post.mock.calls.filter(([url]) => url.endsWith('/cancel'))).toEqual([['/TEST_SALES/sales/orders/SO-7/cancel', undefined, {
        params: { reason: reason === '其他' ? '客户补充说明' : reason },
      }]]);
    } finally {
      wrapper.unmount();
    }
  });
});

async function mountPayments() {
  const wrapper = mount(PaymentRequests, { global: { stubs, directives: { loading: () => undefined } } });
  await flushPromises();
  return wrapper;
}
type PaymentVm = {
  openCreateDialog: () => void;
  openApproveDialog: (row: { id: string; requestNumber: string }) => void;
  createForm: { customerId: string; amount: number };
  approveForm: { action: string };
};

describe('sales payment requests locale binding', () => {
  it.each([
    ['en-US', 'No sales payment requests yet'],
    ['it-IT', 'Nessuna richiesta di pagamento ai clienti'],
  ] as const)('renders the translated empty state in %s', async (locale, title) => {
    i18n.global.locale.value = locale;
    const wrapper = await mountPayments();
    try {
      const emptyState = wrapper.get('[data-testid="list-empty-explain"]');
      expect(emptyState.text()).toContain(title);
      expect(emptyState.text()).not.toMatch(/\p{Script=Han}/u);
    } finally {
      wrapper.unmount();
    }
  });

  it.each([...rejectReasons, '_other'])('sends original rejection reason %s from the Italian form', async (reason) => {
    const wrapper = await mountPayments();
    try {
      const vm = wrapper.vm as unknown as PaymentVm;
      vm.openApproveDialog({ id: 'PR-1', requestNumber: 'PR-1' });
      vm.approveForm.action = 'reject';
      await flushPromises();
      const dialog = wrapper.get('[role="dialog"]');
      const option = dialog.get(`option[value="${reason}"]`);
      expect(option.text()).not.toMatch(/\p{Script=Han}/u);
      await dialog.get('select').setValue(reason);
      if (reason === '_other') await dialog.get('textarea[name="rejectNote"], .compat-field[name="rejectNote"] textarea').setValue('原始补充说明');
      await dialog.get('button[color="error"]').trigger('click');
      await flushPromises();
      expect(io.put).toHaveBeenCalledExactlyOnceWith('/TEST_SALES/payment-requests/PR-1/reject', {
        rejectReason: reason === '_other' ? '原始补充说明' : reason,
      });
    } finally {
      wrapper.unmount();
    }
  });

  it.each(paymentMethods)('sends original payment method code %s from the Italian form', async (method) => {
    const wrapper = await mountPayments();
    try {
      const vm = wrapper.vm as unknown as PaymentVm;
      vm.openCreateDialog();
      vm.createForm.customerId = 'CUSTOMER-1';
      vm.createForm.amount = 123.45;
      await flushPromises();
      const dialog = wrapper.get('[role="dialog"]');
      const option = dialog.get(`option[value="${method}"]`);
      expect(option.text()).not.toMatch(/\p{Script=Han}/u);
      expect(option.text()).not.toBe(method);
      const select = dialog.findAll('select').find(element => element.find(`option[value="${method}"]`).exists());
      await select!.setValue(method);
      await dialog.get('button[color="primary"]').trigger('click');
      await flushPromises();
      expect(io.post).toHaveBeenCalledExactlyOnceWith('/TEST_SALES/payment-requests/sales', {
        customerId: 'CUSTOMER-1', amount: 123.45, paymentMethod: method,
      });
    } finally {
      wrapper.unmount();
    }
  });
});
