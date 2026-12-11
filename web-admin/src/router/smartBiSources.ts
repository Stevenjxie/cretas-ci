import type { LocationQuery } from 'vue-router';
import { smartBiPaths } from './smartBiNavigation';

// Each section uses the permissions of the page that supplied its content.
export const biSources = {
  dashboard: ['/smart-bi/dashboard'],
  overview: ['/analytics/overview'],
  indicators: ['/analytics/indicators'],
  report: ['/analytics/ai-reports'],
  warnings: ['/analytics/alert-dashboard'],
  'data-analysis': ['/production/analysis-query'],
  'workshop-report': ['/production/analysis-query'],
  'bom-achievement': ['/production/analysis-query'],
  'process-io': ['/production/analysis-query'],
  quality: ['/quality/inspections'],
  'labor-efficiency': ['/production/analysis-query'],
  'analytics-efficiency': ['/production-analytics/efficiency'],
  'cost-summary': ['/production-analytics/cost-summary'],
  'factory-cost': ['/production-analytics/cost'],
  'cost-by-product': ['/production-analytics/cost-by-product'],
  'yield-cost': ['/production/analysis-query'],
  'cost-variance': ['/production/cost-variance', '/finance/cost-variance'],
  'cost-exceptions': ['/production/cost-deviation-cases', '/finance/cost-deviation-cases'],
  inventory: ['/analytics/supply-chain'],
  'material-price': ['/warehouse/material-price-trend'],
} as const;

export type BiSource = keyof typeof biSources;

export const productionTabs = [
  { key: 'data-analysis', titleKey: 'common.smartBiNav.productionAnalysis', group: 'production' },
  { key: 'bom-achievement', titleKey: 'common.smartBiNav.bomComparison', group: 'production' },
  { key: 'process-io', titleKey: 'common.smartBiNav.processIo', group: 'production' },
  { key: 'quality', titleKey: 'common.smartBiNav.qualityAnalysis', group: 'production' },
  { key: 'labor-efficiency', titleKey: 'common.smartBiNav.laborEfficiency', group: 'production' },
  { key: 'cost-summary', titleKey: 'common.smartBiNav.costSummary', group: 'cost' },
  { key: 'cost-variance', titleKey: 'common.smartBiNav.costVariance', group: 'cost' },
  { key: 'cost-exceptions', titleKey: 'common.smartBiNav.costExceptions', group: 'cost' },
] as const;

export function smartBiSourcesForRoute(path: string, query: LocationQuery): readonly BiSource[] {
  if (path === smartBiPaths.overview) {
    if (query.focus === 'report') return ['report'];
    if (query.focus === 'warnings') return ['warnings'];
    return ['dashboard', 'overview', 'indicators', 'report', 'warnings'];
  }
  if (path === smartBiPaths.inventory) {
    if (query.section === 'inventory' || query.section === 'material-price') return [query.section];
    return ['inventory', 'material-price'];
  }
  if (path === smartBiPaths.production) {
    if (query.tab === 'data-analysis' && query.section === 'workshop-report') return ['workshop-report'];
    if (query.tab === 'labor-efficiency' && query.section === 'analytics-efficiency') return ['analytics-efficiency'];
    if (query.tab === 'cost-summary' && (query.section === 'yield-cost' || query.section === 'factory-cost' || query.section === 'cost-by-product')) return [query.section];
    const tab = productionTabs.find(tab => tab.key === query.tab);
    return tab ? [tab.key] : [...productionTabs.map(tab => tab.key), 'analytics-efficiency', 'factory-cost', 'cost-by-product', 'yield-cost'];
  }
  return [];
}
