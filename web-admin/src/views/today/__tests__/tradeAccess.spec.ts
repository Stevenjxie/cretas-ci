import { flushPromises, mount } from '@vue/test-utils';
import { beforeEach, expect, it, vi } from 'vitest';
import { get } from '@/api/request';
import { usePermissionStore } from '@/store/modules/permission';
import TodayPage from '../TodayPage.vue';
import TodoPage from '../TodoPage.vue';

vi.mock('@/api/request', () => ({ get: vi.fn(async () => ({ success: true, data: [] })) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'A', user: { id: 1 } }) }));
vi.mock('@/store/modules/permission', () => {
  const perm = { canAccess: vi.fn(), canWrite: () => false };
  return { usePermissionStore: () => perm };
});
vi.mock('@/i18n-pilot/useT', () => ({ useT: () => ({ t: (key: string) => key }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({}) }));
vi.mock('@/composables/useWorkspaceListRefresh', () => ({ useWorkspaceListRefresh: vi.fn() }));
vi.mock('../SourceBlock.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/views/crew/CrewInboxList.vue', () => ({ default: { template: '<div />' } }));
vi.mock('../useToday', async () => {
  const { SRC_IDS } = await import('../todayData');
  const s = Object.fromEntries(SRC_IDS.map(id => [id, { id, state: 'idle' }]));
  return { useToday: () => ({ T: { s }, reload: vi.fn() }) };
});

beforeEach(() => vi.clearAllMocks());

for (const [name, page] of [['today', TodayPage], ['todo', TodoPage]] as const) {
  it.each([[false, true], [true, false], [true, true], [false, false]])(
    name + ' renders and fetches only allowed cards (operations=%s, finance=%s)',
    async (operations, finance) => {
      vi.mocked(usePermissionStore().canAccess).mockImplementation(module =>
        module === 'operations' ? operations : module === 'finance' && finance);
      const wrapper = mount(page, {
        global: { stubs: {
          UCard: { template: '<section><slot name="header" /><slot /></section>' },
          UButton: true, UInput: true, USelect: true,
        } },
      });
      await flushPromises();
      const fees = name === 'today' && finance;
      expect(wrapper.get('[data-testid="' + name + '-page"]').isVisible()).toBe(true);
      expect.soft(wrapper.text().includes('trade.tasks')).toBe(operations);
      expect.soft(wrapper.text().includes('trade.fees')).toBe(fees);
      expect(vi.mocked(get).mock.calls.map(([url]) => url).sort()).toEqual([
        ...(fees ? ['/A/trade-documents/fees'] : []),
        ...(operations ? ['/A/trade-documents/tasks'] : []),
      ]);
      wrapper.unmount();
    },
  );
}
