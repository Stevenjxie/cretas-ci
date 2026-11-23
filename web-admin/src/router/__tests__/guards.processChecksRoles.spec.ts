/**
 * 过程抽检记录路由的岗位闸：模块权限通了，角色不在 meta.roles 也必须送去 /403。
 * 路由 meta 取真实路由表（不手抄角色名单），守卫是真实 setupRouterGuards，只桩登录态与权限快照。
 * 阴性对照：名单内角色同样走这套桩，必须进得去 —— 否则「/403」可能来自桩而不是角色闸。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter, type RouteRecordRaw } from 'vue-router';

type Level = 'rw' | 'r' | 'w' | '-';

const authState = {
  isAuthenticated: true,
  isPlatform: false,
  currentRole: 'quality_inspector',
  factoryId: 'F006',
  factoryType: 'FACTORY' as string | undefined,
  user: { id: 1 } as { id: number } | undefined,
  clearAuth: vi.fn(),
};
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => authState }));

const ALL_DASH: Record<string, Level> = {
  dashboard: 'r', production: '-', warehouse: '-', quality: '-', procurement: '-',
  sales: '-', hr: '-', equipment: '-', finance: '-', system: '-', analytics: '-',
  scheduling: '-', restaurant: '-', rd: '-',
};
const permState = {
  isDbLoaded: true,
  currentPermissions: { ...ALL_DASH, production: 'r', quality: 'rw' } as Record<string, Level>,
  userModuleAccess: {} as Record<string, { override: 'GRANT' | 'DENY' | null }>,
  canAccess: vi.fn((m: string) => (permState.currentPermissions[m] ?? '-') !== '-'),
  setRole: vi.fn(),
  loadFromDb: vi.fn(async () => undefined),
};
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => permState }));

import officialRouter from '@/router';
import { setupRouterGuards } from '../guards';

const Blank = { template: '<div />' };
const record = officialRouter.getRoutes().find((route) => route.name === 'QualityProcessChecks');

async function land(role: string) {
  authState.currentRole = role;
  const routes: RouteRecordRaw[] = [
    { path: '/login', name: 'Login', component: Blank, meta: { requiresAuth: false } },
    { path: '/403', name: 'Forbidden', component: Blank, meta: { requiresAuth: false } },
    { path: '/mobile-only', name: 'MobileOnly', component: Blank, meta: { requiresAuth: false } },
    { path: '/dashboard', name: 'Dash', component: Blank, meta: { requiresAuth: true } },
    { path: '/quality/process-checks', name: 'QualityProcessChecks', component: Blank, meta: record!.meta },
  ];
  const router = createRouter({ history: createMemoryHistory(), routes });
  setupRouterGuards(router);
  await router.push('/quality/process-checks').catch((): void => undefined);
  await router.isReady();
  return router.currentRoute.value.path;
}

beforeEach(() => {
  authState.clearAuth.mockClear();
  authState.isPlatform = false;
  permState.isDbLoaded = true;
  permState.userModuleAccess = {};
});

describe('过程抽检记录：角色不在 meta.roles → /403', () => {
  it('仪器自检：真实路由带模块和角色名单', () => {
    expect(record, '真实路由表里没有 QualityProcessChecks').toBeDefined();
    expect(record!.meta.module).toBe('quality');
    expect(record!.meta.roles as string[]).toEqual(['quality_inspector', 'quality_manager', 'factory_super_admin']);
  });

  it.each(['quality_inspector', 'quality_manager', 'factory_super_admin'])('阴性对照：%s 在名单内，进得去', async (role) => {
    expect(await land(role)).toBe('/quality/process-checks');
  });

  it.each(['production_manager', 'warehouse_manager', 'sales_manager'])('%s 有质检模块权限但不在名单 → /403', async (role) => {
    expect(permState.canAccess('quality')).toBe(true);
    expect(await land(role)).toBe('/403');
  });
});
