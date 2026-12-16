import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { get } from '@/api/request';
import { getCurrentModulePermissions } from '@/api/permissionApi';
import { usePermissionStore } from '../permission';
import { useTaskBadgeStore } from '../taskBadges';
import { useToday } from '@/views/today/useToday';

vi.mock('@/api/request', () => ({
  get: vi.fn(async (url: string) => ({
    success: true, data: url.includes('/task-badges/') ? { state: 'KNOWN', count: 1 } : [{ id: 1 }],
  })),
}));
vi.mock('@/api/permissionApi', () => ({
  getCurrentModulePermissions: vi.fn(),
  getUserModuleAccess: async () => [],
}));
vi.mock('../auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', user: { id: 1551 } }) }));
vi.mock('../disposalApproval', () => ({
  useDisposalApprovalStore: () => ({ ensureLoaded: async () => {}, canApprove: false }),
}));

const requests = (path: string) => vi.mocked(get).mock.calls.filter(([url]) => url === '/F006/' + path);

describe('B841 收货任务请求权限', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
  });

  it.each([
    ['finance_manager', '-', 'r', false],
    ['warehouse_manager', 'rw', '-', true],
    ['warehouse_manager', 'r', '-', true],
    ['warehouse_worker', 'w', '-', false],
    ['warehouse_worker', '-', 'w', true],
    ['warehouse_worker', '-', 'rw', true],
  ] as const)('%s warehouse=%s inventory=%s', async (role, warehouse, inventory, allowed) => {
    vi.mocked(getCurrentModulePermissions).mockResolvedValue({ warehouse, inventory, sales: 'r' });
    const perm = usePermissionStore();
    perm.setRole(role, 'F006', 'FACTORY', 1551, { skipDbLoad: true });
    await perm.loadFromDb();
    expect(perm.isDbLoaded).toBe(true);
    const badges = useTaskBadgeStore();
    badges.setFactory('F006');
    await badges.loadAll();
    const badgeRequests = requests('warehouse/receiving/tasks').length;
    expect(requests('task-badges/sales-orders')).toHaveLength(1);
    vi.mocked(get).mockClear();
    const today = useToday();
    await today.reload();
    expect(requests('task-badges/sales-orders')).toHaveLength(1);
    expect.soft(badgeRequests).toBe(Number(allowed));
    expect.soft(requests('warehouse/receiving/tasks')).toHaveLength(Number(allowed));
    expect(badges.badge('warehouseReceiving')).toBe(allowed ? 1 : null);
    if (allowed) expect(today.T.s.receiving.count).toBe(1);
    else expect(today.T.s.receiving.state).toBe('na');
  });
});
