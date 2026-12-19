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
import BlacklakeProductionOverview from '@/components/dashboard/BlacklakeProductionOverview.vue';
import AppSidebar from '../AppSidebar.vue';

const { get, overview } = vi.hoisted(() => ({ get: vi.fn(), overview: vi.fn() }));
vi.mock('@/api/request', () => ({ get, post: vi.fn(), ApiError: class extends Error {} }));
vi.mock('@/api/smartbi/factoryGold', () => ({
  getExternalProductionOverview: overview,
}));

const tasks = '/F006/warehouse/receiving/tasks';
const finance = '/F006/smart-bi/analysis/finance';
const revenue = (value: number) => ({
  success: true, data: { trendChart: { data: [{ period: '2026-01', revenue: value, cost: 100 }] } },
});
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

const approvals = '/F006/workflow/instances/pending';
const transfers = '/F006/transfers';
const batches = '/F006/material-batches?page=1&size=1';
const alerts = '/F006/material-batches/inventory/alerts';
const widgetPaths = [approvals, transfers, batches, alerts];
function widgetData(url: string, id: number) {
  if (url === batches) return { success: true, data: { totalElements: 630 + id } };
  if (url === alerts) return { success: true, data: Array(40 + id).fill({}) };
  const row = url === approvals
    ? { instanceId: String(id), businessSummary: 'approval-' + id }
    : { id, transferNumber: 'transfer-' + id, status: 'APPROVED', sourceFactoryId: 'F006', targetFactoryId: 'F006' };
  return { success: true, data: { content: [row] } };
}

async function landing(
  role: string,
  pendingReceiving?: Promise<unknown>,
  widgetResponse?: (url: string, id: number) => unknown,
) {
  const pinia = createPinia();
  setActivePinia(pinia);
  identify(role, 1);
  loadPermissions(role, 1);
  const error = vi.spyOn(ElMessage, 'error');
  overview.mockResolvedValue({ success: true, data: null });
  get.mockImplementation(async (url: string) => {
    if (widgetResponse && widgetPaths.includes(url)) {
      return widgetResponse(url, Number(useAuthStore().user?.id));
    }
    if (url === finance) return revenue(useAuthStore().user?.id === 1 ? 7310000 : 9420000);
    if (url === '/F006/reports/dashboard/overview') {
      return { success: true, data: { todayOutput: useAuthStore().user?.id === 1 ? 731 : 942 } };
    }
    if (url.endsWith('/feature-config')) {
      return { success: true, data: [{ moduleId: 'integrations', integrations: {} }] };
    }
    if (url === tasks) {
      if (!usePermissionStore().canRead('warehouse')) {
        ElMessage.error('403');
        throw new Error('403');
      }
      if (pendingReceiving) {
        const first = pendingReceiving;
        pendingReceiving = undefined;
        return first;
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
  it('removes pending rows and warehouse stats while a same-role replacement waits for permissions', async () => {
    const { wrapper } = await landing('warehouse_manager', undefined, widgetData);
    try {
      expect(wrapper.text()).toContain('approval-1');
      expect(wrapper.text()).toContain('transfer-1');
      expect(wrapper.get('.dashboard-warehouse .stat-cards').text()).toContain('631 批');
      expect(wrapper.get('.dashboard-warehouse .stat-cards').text()).toContain('41 项');
      get.mockClear();
      identify('warehouse_manager', 2);
      await flushPromises();
      expect(wrapper.text()).not.toContain('approval-1');
      expect(wrapper.text()).not.toContain('transfer-1');
      expect(wrapper.find('.dashboard-warehouse').exists()).toBe(false);
      expect(get.mock.calls.some(([url]) => widgetPaths.includes(url))).toBe(false);
      loadPermissions('warehouse_manager', 2);
      await flushPromises();
      expect(wrapper.text()).toContain('approval-2');
      expect(wrapper.text()).toContain('transfer-2');
      const stats = wrapper.get('.dashboard-warehouse .stat-cards').text();
      expect(stats).toContain('632 批');
      expect(stats).toContain('42 项');
      expect(stats).not.toContain('631 批');
      expect(stats).not.toContain('41 项');
    } finally {
      wrapper.unmount();
    }
  });

  it('isolates late pending and warehouse responses across immediate account and role changes', async () => {
    let release!: () => void;
    const pending = new Promise<void>(resolve => { release = resolve; });
    const { wrapper } = await landing('warehouse_manager', undefined, async (url, id) => {
      if (id === 1) await pending;
      return widgetData(url, id);
    });
    try {
      for (const path of widgetPaths) {
        expect(get.mock.calls.some(([url]) => url === path)).toBe(true);
      }
      identify('warehouse_manager', 2);
      loadPermissions('warehouse_manager', 2);
      await flushPromises();
      expect(wrapper.get('.dashboard-warehouse .stat-cards').text()).toContain('632 批');
      release();
      await flushPromises();
      expect(wrapper.text()).not.toContain('approval-1');
      expect(wrapper.text()).not.toContain('transfer-1');
      expect(wrapper.text()).toContain('approval-2');
      expect(wrapper.text()).toContain('transfer-2');
      const stats = wrapper.get('.dashboard-warehouse .stat-cards').text();
      expect(stats).toContain('632 批');
      expect(stats).toContain('42 项');
      expect(stats).not.toContain('631 批');
      expect(stats).not.toContain('41 项');
      get.mockClear();
      identify('viewer', 3);
      loadPermissions('viewer', 3);
      await flushPromises();
      expect(wrapper.text()).toContain('approval-3');
      expect(wrapper.text()).not.toContain('approval-2');
      expect(wrapper.text()).not.toContain('transfer-2');
      expect(get.mock.calls.some(([url]) => url === transfers)).toBe(false);
    } finally {
      release();
      wrapper.unmount();
    }
  });

  it('clears finance amounts until the next same-factory manager has permissions', async () => {
    const { wrapper } = await landing('finance_manager');
    try {
      await vi.waitFor(() => expect(wrapper.text()).toContain('731.0'));
      get.mockClear();
      identify('finance_manager', 2);
      await flushPromises();
      expect(wrapper.text()).not.toContain('731.0');
      expect(get.mock.calls.some(([url]) => url === finance)).toBe(false);
      loadPermissions('finance_manager', 2);
      await vi.waitFor(() => expect(wrapper.text()).toContain('942.0'));
      expect(receivingCalls()).toHaveLength(0);
    } finally {
      wrapper.unmount();
    }
  });

  it('ignores late finance results when login and permissions change together', async () => {
    const { wrapper } = await landing('viewer');
    try {
      let finish!: (value: unknown) => void;
      const pending = new Promise(resolve => { finish = resolve; });
      const original = get.getMockImplementation()!;
      get.mockImplementation((url, ...args) => url === finance ? pending : original(url, ...args));
      identify('finance_manager', 3);
      loadPermissions('finance_manager', 3);
      await vi.waitFor(() => expect(get.mock.calls.some(([url]) => url === finance)).toBe(true));
      get.mockImplementation(original);
      identify('finance_manager', 2);
      loadPermissions('finance_manager', 2);
      await vi.waitFor(() => expect(wrapper.text()).toContain('942.0'));
      finish(revenue(7310000));
      await flushPromises();
      expect(wrapper.text()).toContain('942.0');
      expect(wrapper.text()).not.toContain('731.0');
    } finally {
      wrapper.unmount();
    }
  });

  it('isolates native production across same-role viewer logins', async () => {
    const { wrapper } = await landing('viewer');
    try {
      await vi.waitFor(() => expect(wrapper.text()).toContain('731 kg'));
      get.mockClear();
      overview.mockClear();
      identify('viewer', 2);
      await flushPromises();
      expect(wrapper.text()).not.toContain('731 kg');
      expect(get).not.toHaveBeenCalledWith('/F006/reports/dashboard/overview');
      expect(overview).not.toHaveBeenCalled();

      loadPermissions('viewer', 2);
      await vi.waitFor(() => expect(wrapper.text()).toContain('942 kg'));
      expect(wrapper.text()).not.toContain('731 kg');
      expect(overview).toHaveBeenCalledTimes(1);
    } finally {
      wrapper.unmount();
    }
  });

  it('isolates late viewer responses across same-factory logins inside the badge TTL', async () => {
    let finishReceiving!: (value: unknown) => void;
    let finishOverview!: (value: unknown) => void;
    overview.mockImplementationOnce(() => new Promise(resolve => { finishOverview = resolve; }));
    const { wrapper, error } = await landing('viewer', new Promise(resolve => { finishReceiving = resolve; }));
    try {
      const badges = useTaskBadgeStore();
      expect(receivingCalls()).toHaveLength(1);
      expect(badges.loading).toBe(true);
      expect(overview).toHaveBeenCalledTimes(1);
      get.mockClear();
      overview.mockClear();
      identify('finance_manager', 2);
      await flushPromises();
      expect(overview).not.toHaveBeenCalled();
      loadPermissions('finance_manager', 2);
      await refresh();
      finishReceiving({ success: true, data: [{ id: 99 }] });
      finishOverview({ success: false, message: 'stale viewer response' });
      await flushPromises();
      expect(badges.badge('warehouseReceiving')).toBeNull();
      expect(receivingCalls()).toHaveLength(0);
      expect(wrapper.getComponent(BlacklakeProductionOverview).props('error')).toBe('');
      expect(overview).toHaveBeenCalledTimes(1);

      let id = 2;
      for (const role of ['cashier', 'viewer', 'quality_inspector', 'viewer', 'quality_manager']) {
        get.mockClear();
        overview.mockClear();
        identify(role, ++id);
        await flushPromises();
        expect(badges.badge('warehouseReceiving')).toBeNull();
        expect(overview).not.toHaveBeenCalled();
        loadPermissions(role, id);
        await refresh();
        await badges.loadAll();
        const allowed = role === 'viewer';
        expect(receivingCalls(), role).toHaveLength(Number(allowed));
        expect(overview, role).toHaveBeenCalledTimes(Number(allowed));
        expect(wrapper.findAll('.menu-task-badge').map(b => b.text()), role).toEqual(allowed ? ['2'] : []);
      }
      expect(error).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
    }
  }, 15000);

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
