import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import ElementPlus, { ElMessage } from 'element-plus';
import { i18n } from '@/i18n';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { useTaskBadgeStore } from '@/store/modules/taskBadges';
import type { User } from '@/types/auth';
import Dashboard from '@/views/dashboard/index.vue';
import AppSidebar from '../AppSidebar.vue';

const { get, overview } = vi.hoisted(() => ({ get: vi.fn(), overview: vi.fn() }));
vi.mock('@/api/request', () => ({ get, post: vi.fn(), ApiError: class extends Error {} }));
vi.mock('@/api/smartbi/factoryGold', () => ({
  getExternalProductionOverview: overview,
}));

const tasks = '/F006/warehouse/receiving/tasks';
const receivingCalls = () => get.mock.calls.filter(([url]) => url === tasks);
function identify(role: string, id: number) {
  useAuthStore().setUser({
    id, username: 'landing', userType: 'factory',
    factoryUser: { role, factoryId: 'F006', factoryType: 'FACTORY', permissions: [] },
  } as User);
}

function loadPermissions(role: string, id: number) {
  const p = usePermissionStore();
  p.setRole(role, 'F006', 'FACTORY', id, { skipDbLoad: true });
  p.dbPermissions = { ...p.currentPermissions };
  p.isDbLoaded = true;
  p.applyUserModuleAccess([]);
}

async function landing(role: string) {
  const pinia = createPinia();
  setActivePinia(pinia);
  identify(role, 1);
  loadPermissions(role, 1);
  const error = vi.spyOn(ElMessage, 'error');
  overview.mockResolvedValue({ success: true, data: null });
  get.mockImplementation(async (url: string) => {
    if (url.endsWith('/feature-config')) {
      return { success: true, data: [{ moduleId: 'integrations', integrations: {} }] };
    }
    if (url === tasks) {
      if (!usePermissionStore().canRead('warehouse')) {
        ElMessage.error('403');
        throw new Error('403');
      }
      return { success: true, data: [{ id: 1 }, { id: 2 }] };
    }
    return { success: true, data: url.includes('/task-badges/') ? { state: 'KNOWN', count: 0 } : [] };
  });
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/dashboard', component: Dashboard }] });
  await router.push('/dashboard');
  const wrapper = mount({ components: { AppSidebar }, template: '<div><AppSidebar/><router-view/></div>' }, {
    global: {
      plugins: [pinia, router, ElementPlus, i18n],
      stubs: { UAvatar: true, UIcon: true, UButton: true, UCard: true, UKbd: true },
    },
  });
  await refresh();
  return { wrapper, error };
}

async function refresh() {
  await flushPromises();
  await new Promise(resolve => setTimeout(resolve, 400));
  await flushPromises();
}

afterEach(() => {
  vi.restoreAllMocks();
  get.mockReset();
  overview.mockReset();
  localStorage.clear();
});

describe('B860 dashboard sidebar', () => {
  it.each(['finance_manager', 'cashier', 'quality_inspector', 'quality_manager', 'warehouse_manager', 'viewer'])(
    '%s sends only authorized requests and renders the receiving count', async role => {
      const { wrapper, error } = await landing(role);
      try {
        expect(wrapper.find('.dashboard-container').exists()).toBe(true);
        expect(get).toHaveBeenCalledWith('/F006/workflow/instances/pending', expect.anything());
        const allowed = role === 'warehouse_manager' || role === 'viewer';
        expect(receivingCalls()).toHaveLength(Number(allowed));
        expect(overview).toHaveBeenCalledTimes(Number(role === 'finance_manager' || role === 'viewer'));
        const urls = get.mock.calls.map(([url]) => url);
        expect(urls.includes('/F006/task-badges/unordered-inbound')).toBe(allowed);
        expect(urls.includes('/F006/task-badges/sales-orders')).toBe(!role.startsWith('quality_'));
        expect(wrapper.findAll('.menu-task-badge').map(b => b.text())).toEqual(allowed ? ['2'] : []);
        expect(error).not.toHaveBeenCalled();
      } finally {
        wrapper.unmount();
      }
    });

  it('drops cached counts and waits for the new identity in the same factory', async () => {
    const { wrapper } = await landing('warehouse_manager');
    try {
      const badges = useTaskBadgeStore();
      expect(badges.badge('warehouseReceiving')).toBe(2);
      get.mockClear();
      identify('finance_manager', 2);
      await refresh();
      expect(badges.badge('warehouseReceiving')).toBeNull();
      await badges.loadAll(true);
      expect(receivingCalls()).toHaveLength(0);
      loadPermissions('finance_manager', 2);
      await refresh();
      expect(receivingCalls()).toHaveLength(0);
      expect(get).toHaveBeenCalledWith('/F006/task-badges/sales-orders', expect.anything());
    } finally {
      wrapper.unmount();
    }
  });
});
