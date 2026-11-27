import { describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import { isPlatformWorkspaceRoute, setupRouterGuards } from '../guards';
import officialRouter from '../index';
import smartBIRoutes from '../modules/smartbi';
import { isFactoryViewPageRoute } from '@/store/modules/platformFactoryContext';
import { menuConfig, platformMenuConfig } from '@/components/layout/menuConfig';

const auth = vi.hoisted(() => ({
  isAuthenticated: true,
  isPlatform: true,
  currentRole: 'platform_admin',
  factoryId: '',
}));
const factoryView = vi.hoisted(() => ({ isViewingFactory: false }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({
    canAccess: () => true,
    setRole: () => undefined,
    loadFromDb: async () => undefined,
  }),
}));
vi.mock('@/store/modules/platformFactoryContext', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/store/modules/platformFactoryContext')>(),
  usePlatformFactoryContextStore: () => factoryView,
}));

const allowedFactoryPages = [
  '/dashboard', '/production/plans', '/warehouse/materials',
  '/procurement/orders', '/sales/orders', '/quality/label-qc',
];
const platformPages = [...new Set(officialRouter.getRoutes()
  .filter(route => !route.redirect && isPlatformWorkspaceRoute(route.path))
  .map(route => route.path.replace(/:[A-Za-z_]\w*(?:\([^)]*\))?[?+*]?/g, 'test-id')))].sort();

async function navigateInFactoryView(path: string) {
  auth.isPlatform = true;
  auth.currentRole = 'platform_admin';
  auth.factoryId = 'FACTORY_A';
  factoryView.isViewingFactory = true;
  try {
    const matched = officialRouter.resolve(path);
    expect(matched.matched.length).toBeGreaterThan(0);
    const page = { template: '<div />' };
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path, component: page, meta: matched.meta }, { path: '/403', component: page }],
    });
    setupRouterGuards(router);
    await router.push(path + '?view=restored#section');
    return router.currentRoute.value.path;
  } finally {
    factoryView.isViewingFactory = false;
  }
}

describe('platform workspace route boundary', () => {
  it('keeps platform tools and factory console in the platform workspace', () => {
    expect(isPlatformWorkspaceRoute('/platform/factories')).toBe(true);
    expect(isPlatformWorkspaceRoute('/system/llm-usage')).toBe(true);
    expect(isPlatformWorkspaceRoute('/smart-bi/fallback-log')).toBe(true);
  });

  it('keeps every platform-only tool reachable, including conversational factory building', () => {
    for (const path of ['/factory-onboarding', '/factory-review', '/system/ai-intents',
      '/system/encoding-rules', '/system/smartbi-config', '/system/label-qc-platform-diagnostics',
      '/system/data-quality-queue', '/smart-bi/calibration']) {
      expect(isPlatformWorkspaceRoute(path)).toBe(true);
    }
  });

  it('derives the platform sidebar from menuConfig platform-only entries, without factory menus', () => {
    const tools = platformMenuConfig.flatMap((group) => group.children ?? []);
    const paths = tools.map((item) => item.path);
    expect(paths).toContain('/factory-onboarding');
    expect(paths).toContain('/platform/factories');
    expect(paths).toContain('/smart-bi/fallback-log');
    expect(new Set(paths).size).toBe(paths.length);
    for (const item of tools) {
      expect(item.roles).toEqual(['platform_admin']);
    }
    // 工厂自己的就绪页、工厂超级管理员也能用的页面不进平台侧栏
    expect(paths).not.toContain('/factory-readiness');
    expect(paths).not.toContain('/ops/agent-ops');
  });

  it.each([
    ['platform_admin', true, '/smart-bi/fallback-log'],
    ['factory_super_admin', false, '/403'],
    ['viewer', false, '/403'],
  ])('routes %s (platform=%s) to %s for the fallback log', async (role, platform, expectedPath) => {
    auth.currentRole = role;
    auth.isPlatform = platform;
    auth.factoryId = platform ? '' : 'FACTORY_A';
    const fallback = smartBIRoutes[0].children?.find((route) => route.name === 'SmartBIFallbackLog');
    expect(fallback?.meta?.roles).toEqual(['platform_admin']);
    const page = { template: '<div />' };
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/smart-bi/fallback-log', component: page, meta: fallback?.meta },
        { path: '/403', component: page },
      ],
    });
    setupRouterGuards(router);
    await router.push('/smart-bi/fallback-log');
    expect(router.currentRoute.value.path).toBe(expectedPath);
  });

  it('keeps the factory-level permission matrix out of the platform sidebar (needs a factoryId)', () => {
    // 前提: 它在 menuConfig 里确实是 platform_admin 专属叶子 —— 否则下面的「不在」是恒真的
    const leaf = menuConfig.flatMap((group) => group.children ?? [])
      .find((item) => item.path === '/system/permission-matrix');
    expect(leaf?.roles).toEqual(['platform_admin']);

    const paths = platformMenuConfig.flatMap((group) => group.children ?? []).map((item) => item.path);
    expect(paths).not.toContain('/system/permission-matrix');
    expect(isPlatformWorkspaceRoute('/system/permission-matrix')).toBe(false);
  });

  it('does not treat factory daily routes as platform routes', () => {
    expect(isPlatformWorkspaceRoute('/dashboard')).toBe(false);
    expect(isPlatformWorkspaceRoute('/production/batches')).toBe(false);
    expect(isPlatformWorkspaceRoute('/warehouse/inventory-query')).toBe(false);
  });

  it('opens only the reviewed list pages in factory view', () => {
    for (const path of allowedFactoryPages) {
      expect(isFactoryViewPageRoute(path)).toBe(true);
    }
    for (const path of ['/system/features', '/finance', '/hr/employees', '/smart-bi/analysis',
      '/production/plans/1', '/production/plans-evil']) {
      expect(isFactoryViewPageRoute(path)).toBe(false);
    }
  });

  it('discovers platform pages including the console, usage, and fallback log', () => {
    expect(platformPages).toEqual(expect.arrayContaining([
      '/platform/factories', '/system/llm-usage', '/smart-bi/fallback-log',
    ]));
  });

  it.each(platformPages)('blocks the platform page %s in factory view', async path => {
    expect(await navigateInFactoryView(path)).toBe('/403');
  });

  it.each(allowedFactoryPages)('keeps factory-view page %s accessible', async path => {
    expect(await navigateInFactoryView(path)).toBe(path);
  });

  it('denies the production analysis hub in the reviewed factory-view scope', async () => {
    expect(await navigateInFactoryView('/production/analysis-query')).toBe('/403');
  });
});
