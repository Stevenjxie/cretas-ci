/**
 * `meta.mockDemo` 不再绕过权限闸 (P0, 2026-08-25)。
 *
 * 修复前 guards.ts 在**所有**闸之前 early-return:
 *     if (to.meta.mockDemo) { next(); return; }
 * 于是 12 条 scheduling 路由的 ROLE_PATH_WHITELIST / module / modulesAll /
 * hideForFactoryTypes / restaurantRoles / roles 全成死代码 —— 任何已登录用户
 * 手输 URL 就进得去。而它是**静态 route meta**, 没有 env / query / localStorage
 * 开关, 生产构建里恒定生效。
 *
 * 修复后只保留一项豁免: **演示租户** (DEMO_* factoryId) 进 mockDemo 页时跳过
 * `module` 那一道闸 (原注释点名的那个理由), 其余闸对所有人照跑。
 *
 * 路由 meta 直接从**真实 router** 读, 不在这里手抄一份 —— 手抄的那份一定会漂。
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { createRouter, createMemoryHistory, type RouteRecordRaw } from 'vue-router';

const authState = {
  isAuthenticated: true,
  currentRole: 'viewer',
  factoryId: 'F_REAL',
  factoryType: 'FACTORY' as string | undefined,
  user: { id: 1 } as { id: number } | undefined,
  clearAuth: vi.fn(),
};
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => authState }));

const permState = {
  canAccess: vi.fn((_m: string) => false),
  setRole: vi.fn(),
  loadFromDb: vi.fn(async () => undefined),
};
vi.mock('@/store/modules/permission', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/store/modules/permission')>(),
  usePermissionStore: () => permState,
}));

import { setupRouterGuards, isPathAllowedForRole, ROLE_PATH_WHITELIST } from '../guards';
import { COST_PRODUCT_PATH, COST_SUMMARY_PATH } from '../costPagePaths';
import { financeManagerMenu, menuConfig } from '@/components/layout/menuConfig';
import { PERMISSION_MATRIX } from '@/store/modules/permission';
import realRouter from '../index';

describe('finance manager read pages', () => {
  it.each([
    ['/procurement/orders', 'procurement'], ['/production/batches', 'production'],
    ['/warehouse/inventory-query', 'inventory'], ['/warehouse/materials', 'inventory'],
  ])('%s follows its own module and factory denial', async (path, module) => {
    authState.currentRole = 'finance_manager';
    expect(financeManagerMenu.find(item => item.path === path)?.module).toBe(module);
    for (const enabled of [true, false]) {
      permState.canAccess.mockImplementation(m => enabled ? m === module : m !== module);
      const router = makeRouter([path]);
      await router.push(path);
      expect(router.currentRoute.value.path).toBe(enabled ? path : '/403');
      const trailing = makeRouter([path]);
      await trailing.push(path + '/');
      expect(trailing.currentRoute.value.path).toBe(enabled ? path + '/' : '/403');
    }
  });

  it('does not open warehouse pages to other inventory readers', async () => {
    authState.currentRole = 'viewer';
    permState.canAccess.mockImplementation(m => m === 'inventory');
    const router = makeRouter(['/warehouse/materials']);
    await router.push('/warehouse/materials');
    expect(router.currentRoute.value.path).toBe('/403');
  });
});

describe('factory indicator daily entry', () => {
  it('lets finance use the real indicator route but keeps the analytics module gate', async () => {
    authState.isAuthenticated = true;
    authState.currentRole = 'finance_manager';
    authState.factoryType = 'FACTORY';
    const path = '/analytics/indicators';
    permState.canAccess.mockReturnValue(true);
    const allowed = makeRouter([path]);
    await allowed.push(path);
    expect(allowed.currentRoute.value.path).toBe(path);
    permState.canAccess.mockReturnValue(false);
    const denied = makeRouter([path]);
    await denied.push(path);
    expect(denied.currentRoute.value.path).toBe('/403');
  });
});

describe('cost page access parity', () => {
  it('admits exactly the same set of actual roles to both cost routes', async () => {
    const admitted: Record<string, string[]> = { [COST_SUMMARY_PATH]: [], [COST_PRODUCT_PATH]: [] };
    for (const role of Object.keys(PERMISSION_MATRIX)) {
      authState.currentRole = role;
      const level = PERMISSION_MATRIX[role].analytics;
      permState.canAccess.mockReturnValue(level === 'r' || level === 'rw');
      for (const path of [COST_SUMMARY_PATH, COST_PRODUCT_PATH]) {
        const router = makeRouter([path]);
        await router.push(path);
        if (router.currentRoute.value.path === path) admitted[path].push(role);
        else expect(router.currentRoute.value.path).toBe('/403');
      }
    }
    expect(admitted[COST_SUMMARY_PATH]).toContain('finance_manager');
    expect(admitted[COST_PRODUCT_PATH]).toEqual(admitted[COST_SUMMARY_PATH]);
    expect(admitted[COST_SUMMARY_PATH].length).toBeLessThan(Object.keys(PERMISSION_MATRIX).length);
  });
  it('keeps the path and module gates equal for the existing roles', () => {
    // All constrained roles and a representative unconstrained role cover the
    // whole path-whitelist domain, including roles added later.
    const roles = [...new Set([...Object.keys(PERMISSION_MATRIX), ...Object.keys(ROLE_PATH_WHITELIST), '__unrestricted_role__'])];
    const summary = realMetaOf(COST_SUMMARY_PATH);
    const product = realMetaOf(COST_PRODUCT_PATH);
    expect(product.module).toBe(summary.module);
    expect(product.roles).toEqual(summary.roles);
    for (const key of ['requiresAuth', 'modulesAny', 'modulesAll', 'restaurantRoles', 'hideForFactoryTypes']) {
      expect(product[key]).toEqual(summary[key]);
    }
    for (const role of roles) {
      expect(isPathAllowedForRole(role, COST_PRODUCT_PATH)).toBe(isPathAllowedForRole(role, COST_SUMMARY_PATH));
    }
  });

  it('shows both finance entries and lets finance through both real route guards', async () => {
    authState.currentRole = 'finance_manager';
    permState.canAccess.mockReturnValue(true);
    for (const path of [COST_SUMMARY_PATH, COST_PRODUCT_PATH]) {
      const entry = financeManagerMenu.find((item) => item.path === path);
      expect(entry?.module).toBe(realMetaOf(path).module);
      const router = makeRouter([path]);
      await router.push(path);
      expect(router.currentRoute.value.path).toBe(path);
    }
  });

  it('denies the product page when analytics access is absent', async () => {
    authState.currentRole = 'quality_manager';
    permState.canAccess.mockReturnValue(false);
    const router = makeRouter([COST_PRODUCT_PATH]);
    await router.push(COST_PRODUCT_PATH);
    expect(router.currentRoute.value.path).toBe('/403');
  });
});

describe('shortage aliases', () => {
  it.each(['quality', 'procurement', 'sales'])('%s menu points to the shared reachable page', async (module) => {
    const path = `/${module}/shortage-cases`;
    const group = menuConfig.find(item => item.path === `/${module}`);
    expect(group?.children?.find(item => item.path === path)?.module).toBe(module);
    const alias = realRouter.getRoutes().find(route => route.path === path);
    expect(alias?.redirect).toBe('/production/shortage-cases');
    const target = realMetaOf('/production/shortage-cases');
    expect(target.modulesAny).toContain(module);
    authState.currentRole = `${module}_manager`;
    permState.canAccess.mockImplementation((m: string) => m === module);
    const router = makeRouter(['/production/shortage-cases']);
    await router.push('/production/shortage-cases');
    expect(router.currentRoute.value.path).toBe('/production/shortage-cases');
  });
});

const Blank = { template: '<div />' };

/** 真实路由表里那条记录的 meta —— 测试不复制一份, 避免与生产表漂移。 */
function realMetaOf(path: string): Record<string, unknown> {
  const rec = realRouter.getRoutes().find((r) => r.path === path);
  if (!rec) throw new Error(`真实路由表里没有 ${path} —— 路由被改名/删了, 这条测试需要跟着改`);
  return rec.meta as Record<string, unknown>;
}

const LOGISTICS_PAGE = '/scheduling/logistics/stores';   // hideForFactoryTypes: FACTORY / RESTAURANT
const FACTORY_PAGE = '/scheduling/overview';             // hideForFactoryTypes: LOGISTICS
const FINANCE_RETURN_ROUTE = '/finance/return-refunds/:id';
const FINANCE_RETURN_PAGE = '/finance/return-refunds/return-a';

function makeRouter(paths: string[]) {
  const routes: RouteRecordRaw[] = [
    { path: '/403', name: 'Forbidden', component: Blank, meta: { requiresAuth: false } },
    { path: '/login', name: 'Login', component: Blank, meta: { requiresAuth: false } },
    { path: '/dashboard', name: 'Dash', component: Blank, meta: { requiresAuth: true } },
    ...paths.map((p) => ({
      path: p,
      name: `T${p}`,
      component: Blank,
      meta: realMetaOf(p),
    })),
  ];
  const r = createRouter({ history: createMemoryHistory(), routes });
  setupRouterGuards(r);
  return r;
}

function makeFinanceReturnRouter() {
  const routes: RouteRecordRaw[] = [
    { path: '/403', name: 'Forbidden', component: Blank, meta: { requiresAuth: false } },
    { path: '/login', name: 'Login', component: Blank, meta: { requiresAuth: false } },
    { path: '/dashboard', name: 'Dash', component: Blank, meta: { requiresAuth: true } },
    {
      path: FINANCE_RETURN_PAGE,
      name: 'FinanceReturnRefundDetail',
      component: Blank,
      meta: realMetaOf(FINANCE_RETURN_ROUTE),
    },
  ];
  const r = createRouter({ history: createMemoryHistory(), routes });
  setupRouterGuards(r);
  return r;
}

async function land(path: string): Promise<string> {
  const r = makeRouter([LOGISTICS_PAGE, FACTORY_PAGE]);
  await r.push('/dashboard').catch((): void => undefined);
  // /dashboard 本身也会过守卫并调 loadFromDb —— 不清掉的话, 下面那两条
  // 「调了没调 loadFromDb」的断言量到的是热身那一跳, 不是目标那一跳。
  permState.setRole.mockClear();
  permState.loadFromDb.mockClear();
  await r.push(path).catch((): void => undefined);
  await r.isReady();
  return r.currentRoute.value.path;
}

beforeEach(() => {
  authState.isAuthenticated = true;
  authState.currentRole = 'viewer';
  authState.factoryId = 'F_REAL';
  authState.factoryType = 'FACTORY';
  authState.user = { id: 1 };
  permState.canAccess.mockReset();
  permState.canAccess.mockImplementation(() => false);
  permState.setRole.mockClear();
  permState.loadFromDb.mockClear();
});

describe('mockDemo 前置条件', () => {
  it('这两条路由在真实路由表里确实带 mockDemo (否则本文件测的是别的东西)', () => {
    expect(realMetaOf(LOGISTICS_PAGE).mockDemo).toBe(true);
    expect(realMetaOf(FACTORY_PAGE).mockDemo).toBe(true);
    expect(realMetaOf(LOGISTICS_PAGE).module).toBe('scheduling');
    expect(realMetaOf(LOGISTICS_PAGE).hideForFactoryTypes).toEqual(['FACTORY', 'RESTAURANT']);
  });

  it('真实路由表里带 mockDemo 的记录数没有悄悄变化', () => {
    const withFlag = realRouter.getRoutes().filter((r) => r.meta?.mockDemo === true);
    expect(withFlag.length).toBe(12);
  });
});

describe('财务退货退款别名路由', () => {
  it('finance_manager 可进入隐藏财务别名，但质量角色没有 finance 模块时仍被拒绝', async () => {
    const route = realRouter.getRoutes().find((record) => record.name === 'FinanceReturnRefundDetail');
    expect(route?.path).toBe(FINANCE_RETURN_ROUTE);
    expect(route?.meta).toMatchObject({ module: 'finance', hidden: true, title: '退货退款详情' });

    authState.currentRole = 'finance_manager';
    permState.canAccess.mockImplementation((module: string) => module === 'finance');
    const financeRouter = makeFinanceReturnRouter();
    await financeRouter.push(FINANCE_RETURN_PAGE);
    expect(financeRouter.currentRoute.value.path).toBe(FINANCE_RETURN_PAGE);

    authState.currentRole = 'quality_manager';
    permState.canAccess.mockReturnValue(false);
    const qualityRouter = makeFinanceReturnRouter();
    await qualityRouter.push(FINANCE_RETURN_PAGE);
    expect(qualityRouter.currentRoute.value.path).toBe('/403');
  });
});

describe('mockDemo 不再绕过权限闸', () => {
  it('普通租户没有 scheduling 模块 → 403 (核心断言)', async () => {
    authState.factoryId = 'F_REAL';
    authState.factoryType = 'LOGISTICS';   // 让 hideForFactoryTypes 不背这个锅
    permState.canAccess.mockImplementation(() => false);
    expect(await land(LOGISTICS_PAGE)).toBe('/403');
  });

  it('阳性对照: 同一个租户有 scheduling 模块时进得去', async () => {
    authState.factoryId = 'F_REAL';
    authState.factoryType = 'LOGISTICS';
    permState.canAccess.mockImplementation((m: string) => m === 'scheduling');
    expect(await land(LOGISTICS_PAGE)).toBe(LOGISTICS_PAGE);
  });

  it('hideForFactoryTypes 重新生效: FACTORY 租户进物流页 → 403', async () => {
    authState.factoryType = 'FACTORY';
    permState.canAccess.mockImplementation(() => true);
    expect(await land(LOGISTICS_PAGE)).toBe('/403');
  });

  it('ROLE_PATH_WHITELIST 重新生效: finance_manager 有模块也进不去', async () => {
    authState.currentRole = 'finance_manager';
    authState.factoryType = 'LOGISTICS';
    permState.canAccess.mockImplementation(() => true);
    expect(await land(LOGISTICS_PAGE)).toBe('/403');
  });

  it('非演示租户进 mockDemo 页时会真的去加载 DB 权限', async () => {
    authState.factoryType = 'LOGISTICS';
    permState.canAccess.mockImplementation(() => true);
    await land(LOGISTICS_PAGE);
    expect(permState.loadFromDb).toHaveBeenCalled();
  });
});

describe('演示租户仍然进得去 (豁免范围只有 module 一道)', () => {
  it('DEMO_* 租户没有 scheduling 模块也能进演示页', async () => {
    authState.factoryId = 'DEMO_LOGISTICS';
    authState.factoryType = 'LOGISTICS';
    permState.canAccess.mockImplementation(() => false);
    expect(await land(LOGISTICS_PAGE)).toBe(LOGISTICS_PAGE);
  });

  it('演示租户也不豁免 hideForFactoryTypes: DEMO_REST 进物流页 → 403', async () => {
    authState.factoryId = 'DEMO_REST';
    authState.factoryType = 'RESTAURANT';
    permState.canAccess.mockImplementation(() => false);
    expect(await land(LOGISTICS_PAGE)).toBe('/403');
  });

  it('演示租户也不豁免 ROLE_PATH_WHITELIST', async () => {
    authState.factoryId = 'DEMO_LOGISTICS';
    authState.factoryType = 'LOGISTICS';
    authState.currentRole = 'finance_manager';
    permState.canAccess.mockImplementation(() => true);
    expect(await land(LOGISTICS_PAGE)).toBe('/403');
  });

  it('演示租户跳过 loadFromDb (原有行为保留)', async () => {
    authState.factoryId = 'DEMO_LOGISTICS';
    authState.factoryType = 'LOGISTICS';
    permState.canAccess.mockImplementation(() => false);
    await land(LOGISTICS_PAGE);
    expect(permState.loadFromDb).not.toHaveBeenCalled();
    expect(permState.setRole).toHaveBeenCalledWith(
      expect.anything(), 'DEMO_LOGISTICS', expect.anything(), expect.anything(),
      { skipDbLoad: true },
    );
  });

  it('豁免只对 mockDemo 页生效: DEMO 租户进非 mockDemo 的兄弟页仍按模块闸判', async () => {
    // /scheduling/plans/create 没有 mockDemo, 同样 module: 'scheduling'
    const path = '/scheduling/plans/create';
    expect(realMetaOf(path).mockDemo).toBeUndefined();
    authState.factoryId = 'DEMO_LOGISTICS';
    authState.factoryType = 'FACTORY';
    permState.canAccess.mockImplementation(() => false);

    const r = makeRouter([path]);
    await r.push('/dashboard').catch((): void => undefined);
    await r.push(path).catch((): void => undefined);
    expect(r.currentRoute.value.path).toBe('/403');
  });
});
