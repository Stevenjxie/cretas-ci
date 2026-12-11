import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { h } from 'vue';
import { createMemoryHistory, createRouter, type RouteRecordRaw } from 'vue-router';
import productionRouter, { setupRouterGuards } from '@/router';
import { flushPromises, mount } from '@vue/test-utils';
import { createI18n } from 'vue-i18n';
import DashboardDefault from '@/components/dashboard/DashboardDefault.vue';
import QualityRateWidget from '@/components/widgets/endpoint/QualityRateWidget.vue';
import SmartBiProductionCost from '@/views/smart-bi/SmartBiProductionCost.vue';
import { useT } from '@/i18n-pilot/useT';

const auth = vi.hoisted(() => ({
  isAuthenticated: true, isPlatform: false, factoryId: 'F-BI', factoryType: 'CENTRAL_KITCHEN',
  currentRole: 'factory_super_admin', user: { id: 1, username: 'test' },
}));
const access = vi.hoisted(() => ({
  canAccess: vi.fn<(module: string) => boolean>(), getPermissionLevel: vi.fn(() => 'w'), setRole: vi.fn(),
  loadFromDb: vi.fn(), isDbLoaded: true,
  currentPermissions: { sales: 'r', analytics: 'r', production: 'r', quality: 'w' },
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => access }));
vi.mock('@/api/request', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/request')>(),
  get: vi.fn(async () => ({ success: true, data: null })),
}));
vi.mock('@/views/smart-bi/FixedBiSourcePage.vue', () => ({
  default: { template: '<div><slot :has-external-source="false" /></div>' },
}));
vi.mock('@/views/smart-bi/components/analysis/PageAiChatHost.vue', () => ({ default: { template: '<slot />' } }));
vi.mock('@/views/production-analytics/ProductionAnalysis.vue', () => ({
  __esModule: true,
  default: { render: () => h('div') },
}));
vi.mock('@/views/production-analytics/M67YieldCost.vue', () => ({
  __esModule: true,
  default: { render: () => h('div', { 'data-test': 'yield-cost' }) },
}));
vi.mock('@/api/externalIntegrations', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/api/externalIntegrations')>(),
  getFactoryExternalAuthorizations: vi.fn(async () => ({ blacklake: { authorized: true } })),
}));

const blank = { template: '<div />' };
function withBlankComponents(records: readonly RouteRecordRaw[]): RouteRecordRaw[] {
  return records.map(record => ({
    ...record,
    ...('component' in record && record.component ? { component: blank } : {}),
    ...(record.children ? { children: withBlankComponents(record.children) } : {}),
  }) as RouteRecordRaw);
}
const router = createRouter({ history: createMemoryHistory(), routes: withBlankComponents(productionRouter.options.routes) });
setupRouterGuards(router);

beforeEach(() => {
  setActivePinia(createPinia());
  Object.assign(auth, { currentRole: 'factory_super_admin', factoryId: 'F-BI', user: { id: 1, username: 'test' } });
  access.canAccess.mockReturnValue(true);
});


describe('B504 permissions through the production guard', () => {
  const canonicalEntries = [
    ['/smart-bi/overview', '/smart-bi/overview'],
    ['/smart-bi/production-cost', '/smart-bi/production-cost'],
    ['/smart-bi/inventory-material', '/smart-bi/inventory-material'],
    ['/smart-bi/analysis-hub', '/smart-bi/analysis-hub'],
    ['/smart-bi/analysis?tab=query', '/smart-bi/analysis'],
    ['/smart-bi/data', '/smart-bi/query-templates'],
  ] as const;

  it.each(canonicalEntries)('allows %s with the original source permissions', async (url, landing) => {
    const { path, query } = router.resolve(url);
    await router.push({ path, query, force: true });
    expect(router.currentRoute.value.path).toBe(landing);
    expect(router.currentRoute.value.matched.at(-1)?.components?.default).toBeTruthy();
  });

  it.each(canonicalEntries)('denies %s to a sales-only role', async (url) => {
    auth.currentRole = 'sales_manager';
    access.canAccess.mockImplementation(module => ['dashboard', 'sales'].includes(module));
    const { path, query } = router.resolve(url);
    await router.push({ path, query, force: true });
    expect(router.currentRoute.value.path).toBe('/403');
  });
});

const legacy = [
  ['/smart-bi', '/smart-bi/overview'],
  ['/analytics', '/smart-bi/overview'],
  ['/smart-bi/dashboard', '/smart-bi/overview'],
  ['/smart-bi/whatif', '/smart-bi/overview'],
  ['/smart-bi/gold-preview', '/smart-bi/overview'],
  ['/analytics/overview', '/smart-bi/overview'],
  ['/analytics/indicators', '/smart-bi/overview'],
  ['/analytics/ai-reports', '/smart-bi/overview?focus=report'],
  ['/analytics/alert-dashboard', '/smart-bi/overview?focus=warnings'],
  ['/production/analysis-query', '/smart-bi/production-cost?tab=data-analysis'],
  ['/production-analytics/production', '/smart-bi/production-cost?tab=data-analysis'],
  ['/production/bom-achievement', '/smart-bi/production-cost?tab=bom-achievement'],
  ['/production/process-io', '/smart-bi/production-cost?tab=process-io'],
  ['/production/labor-efficiency', '/smart-bi/production-cost?tab=labor-efficiency'],
  ['/production-analytics/efficiency', '/smart-bi/production-cost?tab=labor-efficiency&section=analytics-efficiency'],
  ['/analytics/production-report', '/smart-bi/production-cost?tab=data-analysis&section=workshop-report'],
  ['/production-analytics/yield-cost', '/smart-bi/production-cost?tab=cost-summary&section=yield-cost'],
  ['/production-analytics/cost', '/smart-bi/production-cost?tab=cost-summary&section=factory-cost'],
  ['/production-analytics/cost-summary', '/smart-bi/production-cost?tab=cost-summary'],
  ['/lsm/cost', '/smart-bi/production-cost?tab=cost-summary'],
  ['/production/cost-variance', '/smart-bi/production-cost?tab=cost-variance'],
  ['/finance/cost-variance', '/smart-bi/production-cost?tab=cost-variance'],
  ['/production/cost-deviation-cases', '/smart-bi/production-cost?tab=cost-exceptions'],
  ['/finance/cost-deviation-cases', '/smart-bi/production-cost?tab=cost-exceptions'],
  ['/analytics/supply-chain', '/smart-bi/inventory-material?section=inventory'],
  ['/warehouse/material-price-trend', '/smart-bi/inventory-material?section=material-price'],
  ['/smart-bi/finance', '/smart-bi/analysis-hub?tab=finance&section=analysis'],
  ['/smart-bi/financial-dashboard', '/smart-bi/analysis-hub?tab=finance'],
  ['/smart-bi/sales', '/smart-bi/analysis-hub?tab=sales'],
  ['/analytics/trends', '/smart-bi/analysis-hub?tab=trend'],
  ['/analytics/kpi', '/smart-bi/analysis-hub?tab=kpi'],
  ['/indicator-center', '/smart-bi/analysis-hub?tab=kpi&sub=indicator'],
  ['/smart-bi/query', '/smart-bi/analysis?tab=query'],
] as const;

async function checkLanding(from: string, target: string) {
  const input = router.resolve(from);
  const query = { ...input.query, startDate: '2026-11-01', q: '产量', order: '91', session: 'qa', tags: ['a', 'b'] };
  await router.push({ path: input.path, query, hash: '#details', force: true });
  const expected = router.resolve(target);
  expect(router.currentRoute.value.path).toBe(expected.path);
  expect(router.currentRoute.value.query).toEqual({ ...query, ...expected.query });
  expect(router.currentRoute.value.hash).toBe('#details');
}

describe('B504 正式路由', () => {
  it.each(legacy)('%s → %s', checkLanding);

  it.each([
    ['/analytics/ai-reports/71', '/smart-bi/overview?focus=report&reportId=71'],
    ['/analytics/overview?view=product-cost', '/smart-bi/production-cost?tab=cost-summary'],
    ['/production/analysis-query?tab=process-io', '/smart-bi/production-cost?tab=process-io'],
    ['/production/analysis-query?tab=workshop-report', '/smart-bi/production-cost?tab=data-analysis&section=workshop-report'],
    ['/production/analysis-query?tab=yield-cost', '/smart-bi/production-cost?tab=cost-summary&section=yield-cost'],
    ['/quality/inspections', '/smart-bi/production-cost?tab=quality'],
    ['/quality/inspections?view=records', '/quality/inspections'],
    ['/quality/inspections?batchId=42&stage=final', '/quality/inspections'],
    ['/smart-bi/analysis-hub?tab=factory', '/smart-bi/analysis-hub?tab=kpi&section=factory'],
    ['/smart-bi/analysis-hub?tab=indicator', '/smart-bi/analysis-hub?tab=kpi&sub=indicator'],
    ['/smart-bi/analysis-hub?tab=kpi&sub=indicator', '/smart-bi/analysis-hub?tab=kpi&sub=indicator'],
    ['/unified/reports', '/smart-bi/query-templates?view=custom-reports'],
    ['/smart-bi/production-cost?tab=cost-summary&section=cost-by-product', '/smart-bi/production-cost?tab=cost-summary&section=cost-by-product'],
    ['/production-analytics/cost-by-product', '/production-analytics/cost-by-product'],
    ['/smart-bi/query-templates?view=custom-reports', '/smart-bi/query-templates?view=custom-reports'],
  ])('兼容深链 %s → %s', checkLanding);

  it('财务旧视图保留子页签与财务分析定位', async () => {
    await router.push('/smart-bi/finance?tab=cost&storeId=42');
    expect(router.currentRoute.value.query).toEqual({ financeTab: 'cost', tab: 'finance', section: 'analysis', storeId: '42' });
  });

  it('财务主管可进原财务来源，成本差异的生产旧链仍被拒绝', async () => {
    auth.currentRole = 'finance_manager';
    await router.push('/finance/cost-variance');
    expect(router.currentRoute.value.path).toBe('/smart-bi/production-cost');
    await router.push('/dashboard');
    await router.push('/production/cost-variance');
    expect(router.currentRoute.value.path).toBe('/403');
  });

  it('数据分析权限不能打开仓储来源，进销存总览仍可用', async () => {
    access.canAccess.mockImplementation(module => module === 'analytics');
    await router.push('/smart-bi/inventory-material?section=inventory');
    expect(router.currentRoute.value.path).toBe('/smart-bi/inventory-material');
    for (const path of ['/warehouse/material-price-trend', '/smart-bi/inventory-material?section=material-price']) {
      await router.push(path);
      expect(router.currentRoute.value.path).toBe('/403');
    }
  });

  it('真实租户与账号组合限制体验入口，同角色常规身份仍能进业务路由', async () => {
    await router.push('/system/products');
    expect(router.currentRoute.value.path).toBe('/system/products');
    Object.assign(auth, { factoryId: 'LIUSHANMEN', user: { id: 2, username: 'lsm_trial' } });
    await router.push('/dashboard');
    expect(router.currentRoute.value.path).toBe('/smart-bi/overview');
    for (const path of ['/system/products', '/quality/inspections?view=records', '/smart-bi/upload', '/smart-bi/food-kb-feedback']) {
      await router.push(path);
      expect(router.currentRoute.value.path).toBe('/403');
    }
    await router.push('/smart-bi/query?session=trial');
    expect(router.currentRoute.value.fullPath).toBe('/smart-bi/analysis?session=trial&tab=query');
  });
});

describe('B504 keeps original policies inside each consolidated entry', () => {
  it.each([
    '/smart-bi/upload',
    '/smart-bi/query-templates',
    '/smart-bi/data-completeness',
    '/smart-bi/mapping-review',
    '/external-software',
    '/smart-bi/food-kb-feedback',
  ])('denies the data management URL %s without its source module', async (url) => {
    auth.currentRole = 'sales_manager';
    access.canAccess.mockImplementation(module => module === 'sales');
    await router.push(url);
    expect(router.currentRoute.value.path).toBe('/403');
  });

  it('retains analytics-only cost access without allowing quality, production or priced warehouse sources', async () => {
    access.canAccess.mockImplementation(module => ['analytics'].includes(module));
    await router.push('/smart-bi/production-cost?tab=cost-summary&section=cost-by-product');
    expect(router.currentRoute.value.path).toBe('/smart-bi/production-cost');
    for (const path of ['/smart-bi/production-cost?tab=quality', '/production/cost-variance', '/warehouse/material-price-trend']) {
      await router.push(path);
      expect(router.currentRoute.value.path).toBe('/403');
    }
  });

  it('keeps an authorized production-only data menu child reachable through the parent URL', async () => {
    access.canAccess.mockImplementation(module => module === 'production');
    await router.push('/smart-bi/data?period=month#filters');
    expect(router.currentRoute.value.fullPath).toBe('/external-software?period=month#filters');
  });
});

describe('B504 dashboard inspection shortcuts', () => {
  const i18n = createI18n({ legacy: false });
  const clickTargets = [
    ['dashboard', DashboardDefault, '.module-item'],
    ['quality rate widget', QualityRateWidget, '.widget-base-empty button'],
  ] as const;

  it.each(clickTargets)('opens inspection records from %s', async (_name, component, selector) => {
    auth.currentRole = 'quality_inspector';
    access.canAccess.mockImplementation(module => module === 'dashboard' || module === 'quality');
    await router.push('/dashboard');
    const wrapper = mount(component, {
      global: {
        plugins: [router, i18n],
        directives: { loading: () => {} },
        stubs: {
          ElCard: { template: '<div><slot name="header" /><slot /></div>' },
          ElButton: { template: '<button><slot /></button>' },
          ElEmpty: { template: '<div><slot /></div>' },
          ElIcon: true,
          ElTag: true,
        },
      },
    });
    try {
      if (component === QualityRateWidget) await wrapper.get('button[title="刷新"]').trigger('click');
      await flushPromises();
      await wrapper.get(selector).trigger('click');
      await flushPromises();
      expect(router.currentRoute.value.name).toBe('QualityInspections');
      expect(router.currentRoute.value.fullPath).toBe('/quality/inspections?view=records');
    } finally {
      wrapper.unmount();
    }
  });
});

it('B504 opens the only permitted cost subsection for central-kitchen production staff', async () => {
  auth.currentRole = 'production_manager';
  access.canAccess.mockImplementation(module => module === 'production');
  await router.push('/smart-bi/production-cost?tab=cost-summary');
  expect(router.currentRoute.value.path).toBe('/403');

  await router.push('/smart-bi/production-cost?tab=data-analysis&period=month#filters');
  const wrapper = mount(SmartBiProductionCost, {
    global: {
      plugins: [router],
      stubs: {
        ElButton: { template: '<button><slot /></button>' },
        ElEmpty: true,
      },
    },
  });
  try {
    const { t } = useT();
    const costTab = wrapper.findAll('button').find(button => button.text() === t('common.smartBiNav.costSummary'));
    expect(costTab).toBeDefined();
    await costTab?.trigger('click');
    await flushPromises();

    expect(router.currentRoute.value.path).toBe('/smart-bi/production-cost');
    expect(router.currentRoute.value.query).toEqual({ tab: 'cost-summary', section: 'yield-cost', period: 'month' });
    expect(router.currentRoute.value.hash).toBe('#filters');
    const sectionButtons = wrapper.findAll('nav').at(-1)?.findAll('button').map(button => button.text());
    expect(sectionButtons).toEqual([t('common.smartBiNav.outboundCosting')]);
    await vi.waitFor(() => expect(wrapper.find('[data-test="yield-cost"]').exists()).toBe(true));
  } finally {
    wrapper.unmount();
  }
});
