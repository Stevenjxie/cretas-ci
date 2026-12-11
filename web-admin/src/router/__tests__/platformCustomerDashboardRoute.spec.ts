import { describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import { isPlatformWorkspaceRoute, setupRouterGuards } from '../guards';
import officialRouter from '../index';
import { menuConfig, platformMenuConfig, type MenuItem } from '@/components/layout/menuConfig';
import { isFactoryViewPageRoute } from '@/store/modules/platformFactoryContext';
import { navigationLabel } from '@/i18n/navigation';
import zhNav from '@/locales/zh-CN/nav.json';
import enNav from '@/locales/en-US/nav.json';
import itNav from '@/locales/it-IT/nav.json';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const PAGE = '/platform/customer-dashboard';
const factoryViewPaths = readFileSync(resolve(process.cwd(),
  '../backend/java/cretas-api/src/main/resources/platform/factory-view-read-paths.json'), 'utf8');

const auth = vi.hoisted(() => ({
  isAuthenticated: true,
  isPlatform: true,
  currentRole: 'platform_admin',
  factoryId: '',
  factoryType: '',
  user: { id: 1 },
}));
const factoryView = vi.hoisted(() => ({ isViewingFactory: false }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({
    // Every module is open: the only thing left to stop a factory account is the route's own roles.
    canAccess: () => true,
    setRole: () => undefined,
    loadFromDb: async () => undefined,
    isDbLoaded: false,
    currentPermissions: {},
  }),
}));
vi.mock('@/store/modules/platformFactoryContext', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/store/modules/platformFactoryContext')>(),
  usePlatformFactoryContextStore: () => factoryView,
}));

async function landingFor(who: { platform: boolean; role: string; factoryId: string; viewing?: boolean }, path = PAGE) {
  auth.isPlatform = who.platform;
  auth.currentRole = who.role;
  auth.factoryId = who.factoryId;
  factoryView.isViewingFactory = !!who.viewing;
  try {
    const matched = officialRouter.resolve(path);
    expect(matched.matched.length, `${path} is a registered route`).toBeGreaterThan(0);
    const page = { template: '<div />' };
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path, component: page, meta: matched.meta },
        { path: '/403', component: page },
        { path: '/platform/factories', component: page },
      ],
    });
    setupRouterGuards(router);
    await router.push(path);
    return router.currentRoute.value.path;
  } finally {
    factoryView.isViewingFactory = false;
  }
}

function leaves(items: readonly MenuItem[]): MenuItem[] {
  return items.flatMap((item) => (item.children?.length ? leaves(item.children) : [item]));
}

describe('platform customer dashboard route', () => {
  it('is a platform workspace route listed in the platform sidebar only', () => {
    expect(isPlatformWorkspaceRoute(PAGE)).toBe(true);
    const platformLeaf = leaves(platformMenuConfig).filter((item) => item.path === PAGE);
    expect(platformLeaf).toHaveLength(1);
    expect(platformLeaf[0].roles).toEqual(['platform_admin']);
    expect(leaves(menuConfig).some((item) => item.path === PAGE)).toBe(false);
    expect(officialRouter.resolve(PAGE).meta.roles).toEqual(['platform_admin']);
  });

  it('opens for a platform account in the platform workspace', async () => {
    expect(await landingFor({ platform: true, role: 'platform_admin', factoryId: '' })).toBe(PAGE);
  });

  it.each(['factory_super_admin', 'finance_manager', 'sales_manager', 'dispatcher'])(
    'sends a %s factory account that types the link to 403', async (role) => {
      expect(await landingFor({ platform: false, role, factoryId: 'F006' })).toBe('/403');
    });

  it('lets the same factory account into a page without the platform role, so the 403 is this route\'s', async () => {
    const page = { template: '<div />' };
    auth.isPlatform = false;
    auth.currentRole = 'factory_super_admin';
    auth.factoryId = 'F006';
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: PAGE, component: page, meta: { requiresAuth: true, module: 'system' } }, { path: '/403', component: page }],
    });
    setupRouterGuards(router);
    await router.push(PAGE);
    expect(router.currentRoute.value.path).toBe(PAGE);
  });

  it('stays out of factory read-only view: the 2026-12-11 decision keeps the dashboard out of that mode', async () => {
    expect(isFactoryViewPageRoute(PAGE)).toBe(false);
    expect(await landingFor({ platform: true, role: 'platform_admin', factoryId: 'F006', viewing: true })).toBe('/403');
    expect(factoryViewPaths.length).toBeGreaterThan(100);
    expect(factoryViewPaths).not.toContain('smart-bi/dashboard');
  });

  it('has a sidebar label in Chinese, English and Italian', () => {
    const key = 'nav.menu.customer_dashboard';
    const title = leaves(platformMenuConfig).find((item) => item.path === PAGE)?.title ?? '';
    expect((zhNav as Record<string, string>)[key]).toBe(title);
    expect(navigationLabel(title)).toBe(title);
    for (const catalog of [enNav, itNav] as Array<Record<string, string>>) {
      expect(catalog[key]).toBeTruthy();
      expect(/\p{Script=Han}/u.test(catalog[key])).toBe(false);
    }
    expect(officialRouter.resolve(PAGE).meta.title).toBe(title);
  });
});
