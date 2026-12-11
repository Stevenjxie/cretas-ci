import type { LocationQuery, LocationQueryRaw, RouteLocation, RouteLocationRaw } from 'vue-router';

export const smartBiPaths = {
  overview: '/smart-bi/overview',
  production: '/smart-bi/production-cost',
  inventory: '/smart-bi/inventory-material',
  business: '/smart-bi/analysis-hub',
  ask: '/smart-bi/analysis',
  data: '/smart-bi/data',
} as const;

const { overview, production, inventory, business, ask } = smartBiPaths;
type Landing = readonly [string, LocationQueryRaw?];
const productionTab = (tab: string, section?: string): Landing =>
  [production, { tab, section }];

const legacy = {
  '/smart-bi': [overview],
  '/analytics': [overview],
  '/smart-bi/dashboard': [overview],
  '/smart-bi/whatif': [overview],
  '/smart-bi/gold-preview': [overview],
  '/analytics/overview': [overview],
  '/analytics/indicators': [overview],
  '/analytics/ai-reports': [overview, { focus: 'report' }],
  '/analytics/ai-reports/:reportId': [overview, { focus: 'report' }],
  '/analytics/alert-dashboard': [overview, { focus: 'warnings' }],
  '/production/analysis-query': productionTab('data-analysis'),
  '/production-analytics/production': productionTab('data-analysis'),
  '/production/bom-achievement': productionTab('bom-achievement'),
  '/production/process-io': productionTab('process-io'),
  '/production/labor-efficiency': productionTab('labor-efficiency'),
  '/production-analytics/efficiency': productionTab('labor-efficiency', 'analytics-efficiency'),
  '/analytics/production-report': productionTab('data-analysis', 'workshop-report'),
  '/production-analytics/yield-cost': productionTab('cost-summary', 'yield-cost'),
  '/production-analytics/cost': productionTab('cost-summary', 'factory-cost'),
  '/production-analytics/cost-summary': productionTab('cost-summary'),
  '/lsm/cost': productionTab('cost-summary'),
  '/production/cost-variance': productionTab('cost-variance'),
  '/finance/cost-variance': productionTab('cost-variance'),
  '/production/cost-deviation-cases': productionTab('cost-exceptions'),
  '/finance/cost-deviation-cases': productionTab('cost-exceptions'),
  '/analytics/supply-chain': [inventory, { section: 'inventory' }],
  '/warehouse/material-price-trend': [inventory, { section: 'material-price' }],
  '/smart-bi/finance': [business, { tab: 'finance', section: 'analysis' }],
  '/smart-bi/financial-dashboard': [business, { tab: 'finance' }],
  '/smart-bi/sales': [business, { tab: 'sales' }],
  '/analytics/trends': [business, { tab: 'trend' }],
  '/analytics/kpi': [business, { tab: 'kpi' }],
  '/indicator-center': [business, { tab: 'kpi' }],
  '/smart-bi/query': [ask, { tab: 'query' }],
  '/unified/reports': ['/smart-bi/query-templates', { view: 'custom-reports' }],
} satisfies Record<string, Landing>;

export const legacySmartBiPaths: ReadonlySet<string> = new Set(Object.keys(legacy));

export function inspectionRecords(query: LocationQuery): boolean {
  return query.view === 'records' || ['batchId', 'batchNumber', 'inspectionId', 'id', 'stage', 'no', 'inspectionNo']
    .some(key => query[key] != null);
}

export function legacySmartBiRedirect(path: string, to: RouteLocation): RouteLocationRaw | undefined {
  if (path === '/quality/inspections') {
    if (inspectionRecords(to.query)) return;
    return { path: production, query: { ...to.query, tab: 'quality' }, hash: to.hash };
  }
  const landing = (legacy as Record<string, Landing | undefined>)[path];
  if (!landing) return;
  const [target, selection] = landing;
  const query: LocationQueryRaw = { ...to.query, ...selection };
  if (selection?.section === undefined && to.query.section !== undefined) query.section = to.query.section;
  if (path === '/analytics/overview' && to.query.view === 'product-cost') {
    return { path: production, query: { ...to.query, tab: 'cost-summary' }, hash: to.hash };
  }
  if (path === '/production/analysis-query' || path === '/production-analytics/production') {
    const tab = to.query.tab;
    if (tab === 'workshop-report') Object.assign(query, { tab: 'data-analysis', section: tab });
    if (tab === 'yield-cost') Object.assign(query, { tab: 'cost-summary', section: tab });
    if (tab === 'bom-achievement' || tab === 'process-io' || tab === 'labor-efficiency') query.tab = tab;
  }
  if (path === '/analytics/ai-reports/:reportId') query.reportId = to.params.reportId;
  if (path === '/smart-bi/finance' && to.query.tab != null) query.financeTab = to.query.tab;
  if (path === '/indicator-center') query.sub = 'indicator';
  return { path: target, query, hash: to.hash };
}

export function normalizeBusinessQuery(query: LocationQuery): LocationQueryRaw | undefined {
  if (query.tab === 'factory') return { ...query, tab: 'kpi', section: 'factory' };
  if (query.tab === 'indicator') return { ...query, tab: 'kpi', sub: 'indicator' };
}

// These are the authenticated factory identities allocated for the B502 sidebar.
export function isSmartBiTrial(factoryId: string | null | undefined, username: string | undefined): boolean {
  return factoryId === 'LIUSHANMEN' && (username === 'lsm_trial' || username === 'lsm_trial01');
}

export const trialDataPaths = [
  '/smart-bi/query-templates', '/smart-bi/data-completeness', '/smart-bi/mapping-review', '/external-software',
] as const;

export const smartBiDataMenuPaths = ['/smart-bi/upload', ...trialDataPaths, '/smart-bi/food-kb-feedback'] as const;

export function isTrialSmartBiPath(path: string): boolean {
  return Object.values(smartBiPaths).some(entry => entry === path)
    || trialDataPaths.some(entry => entry === path);
}
