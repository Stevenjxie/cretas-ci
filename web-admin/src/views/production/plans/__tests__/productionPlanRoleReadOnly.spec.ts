import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { reactive, ref } from 'vue';
import { flushPromises, shallowMount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import { loadLocaleModule } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import Plans from '../list.vue';

const mocks = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), put: vi.fn(), sales: '-', finance: '-',
  customerFailure: false, customerMalformed: false }));
vi.mock('@/api/request', () => ({ get: mocks.get, post: mocks.post, put: mocks.put, default: { get: mocks.get, post: mocks.post } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', user: {}, isAuthenticated: true }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => reactive({
  isDbLoaded: true, dbLoadError: null, currentUserId: 'production-user', canViewPrice: false,
  canWrite: () => true, canAccess: () => true,
  getPermissionLevel: (module: 'sales' | 'finance') => mocks[module],
}) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
  useRoute: () => ({ query: {}, path: '/production/plans' }) }));
vi.mock('@/composables/useWorkflowStats', () => ({ useWorkflowStats: () => ({ stats: ref(null), refresh: vi.fn() }) }));
vi.mock('@/composables/useListSummary', () => ({ useListSummary: () => ({ summary: ref(null), loading: ref(false), error: ref(null), refresh: vi.fn() }) }));

describe('real mounted production plan page customer wiring', () => {
  afterEach(() => setExplicitLocale('zh-CN'));
  beforeEach(() => {
    setActivePinia(createPinia()); vi.clearAllMocks(); mocks.sales = '-'; mocks.finance = '-'; mocks.customerFailure = false;
    mocks.customerMalformed = false;
    mocks.get.mockImplementation(async (url: string) => {
      if (url.endsWith('/customers')) {
        if (mocks.customerFailure) throw new Error('customer API unavailable');
        if (mocks.customerMalformed) return { success: true, data: {} };
        return { success: true, data: [{ id: 'customer-1', name: 'Authorized customer' }] };
      }
      return { success: true, data: { content: [], totalElements: 0 } };
    });
  });
  function mountPage() {
    return shallowMount(Plans, { global: { renderStubDefaultSlot: true,
      stubs: { ...nuxtPilotStubs, ProductionTable: { template: '<div />' }, CompatTable: { template: '<div />' } },
      directives: { loading: () => {} }, config: { warnHandler: () => {} } } });
  }
  it.each([
    ['zh-CN', '先解锁，再取消空计划'],
    ['en-US', 'Unlock the plan, then cancel it'],
    ['it-IT', 'Sblocca il piano, poi annullalo'],
  ] as const)('renders the next action in %s using the action code', async (locale, expected) => {
    await loadLocaleModule('production');
    setExplicitLocale(locale);
    const page = mountPage();
    await flushPromises();
    const vm = page.vm as unknown as { nextStepText: (row: Record<string, unknown>) => string };
    expect(vm.nextStepText({
      status: 'PENDING', nextAction: '旧接口的中文提示', nextActionCode: 'UNLOCK_TO_CANCEL',
    })).toBe(expected);
    expect(vm.nextStepText({ status: 'CANCELLED', nextAction: '旧接口的中文提示' }))
      .not.toContain('旧接口的中文提示');
    page.unmount();
  });
  it.each([
    ['报工数据缺失，人工补录', 0],
    ['外部半成品领用补录', 1],
    ['报工与实际不符，人工核对', 2],
    ['原始班组补录说明', 3],
  ] as const)('it-IT sends the original manual closeout reason %s', async (original, optionIndex) => {
    await loadLocaleModule('production');
    setExplicitLocale('it-IT');
    mocks.post.mockResolvedValue({ success: true });
    const page = mountPage();
    await flushPromises();
    const vm = page.vm as unknown as {
      completeRow: { id: string; unit: string; plannedQuantity: number };
      manualOverrideReasons: { label: string; value: string }[];
      materialBatchOptions: { id: string; currentQuantity: number; unit: string }[];
      completeForm: {
        actualQuantity: number;
        manualOverrideReason: string;
        otherManualOverrideReason: string;
        rawMaterialConsumptions: unknown[];
        laborDeferredReason: string;
      };
      submitComplete: () => Promise<void>;
    };
    vm.completeRow = { id: 'plan-i18n', unit: 'kg', plannedQuantity: 10 };
    const option = vm.manualOverrideReasons[optionIndex]!;
    expect(option.label).not.toMatch(/\p{Script=Han}/u);
    vm.completeForm.actualQuantity = 1;
    vm.completeForm.manualOverrideReason = option.value;
    vm.completeForm.otherManualOverrideReason = optionIndex === 3 ? original : '';
    vm.materialBatchOptions = [{ id: 'raw-1', currentQuantity: 2, unit: 'kg' }];
    vm.completeForm.rawMaterialConsumptions = [{ materialBatchId: 'raw-1', quantity: 1, note: '', source: 'MANUAL' }];
    vm.completeForm.laborDeferredReason = 'work log pending';
    await vm.submitComplete();
    expect(mocks.post).toHaveBeenCalledWith('/F006/production-plans/plan-i18n/settle',
      expect.objectContaining({ manualOverride: true, manualOverrideReason: original }),
      { _handledErrorCodes: ['COMPLETION_UNINSPECTED_CONFIRM_REQUIRED'] });
    page.unmount();
  });
  it('does not request the roster even when UI module access is granted; other production loads still run', async () => {
    const page = mountPage(); await flushPromises();
    expect(mocks.get.mock.calls.some(([url]) => String(url).endsWith('/customers'))).toBe(false);
    expect(mocks.get.mock.calls.some(([url]) => String(url).includes('production-plans'))).toBe(true);
    expect(page.text()).toContain('当前账号无客户名单读取权限');
    expect(page.find('[label="关联客户(选填)"]').findComponent({ name: 'CompatSelect' }).props('disabled')).toBe(true);
    expect(mocks.post).not.toHaveBeenCalled(); expect(mocks.put).not.toHaveBeenCalled();
  });
  it('uses the actual customer endpoint for an effective reader', async () => {
    mocks.sales = 'r'; const page = mountPage(); await flushPromises();
    expect(mocks.get).toHaveBeenCalledWith('/F006/customers', { params: { size: 200 } });
    expect(page.find('[data-testid="plan-customer-read-status"]').exists()).toBe(false);
    expect(page.find('[label="关联客户(选填)"]').findComponent({ name: 'CompatSelect' }).props('disabled')).toBe(false);
  });
  it('shows an authorized API failure instead of silently presenting an empty roster', async () => {
    mocks.finance = 'rw'; mocks.customerFailure = true;
    const page = mountPage(); await flushPromises();
    expect(page.text()).toContain('customer API unavailable'); expect(page.text()).not.toContain('暂无可关联客户');
  });
  it('rejects a malformed successful roster response instead of treating it as empty', async () => {
    mocks.sales = 'rw'; mocks.customerMalformed = true;
    const page = mountPage(); await flushPromises();
    expect(page.text()).toContain('客户列表响应无效，请重试');
    expect(page.text()).not.toContain('暂无可关联客户');
  });
});
