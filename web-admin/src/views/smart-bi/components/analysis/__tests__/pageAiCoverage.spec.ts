/**
 * B525 覆盖闸：「生产管理 → 生产分析」各页签 + 「数据与分析」菜单下的数据页，每一页都必须
 *   (1) 在页面里 usePageAiContexts 交出本页图表摘要；
 *   (2) 路由层有统一抽屉 (fixedBiRoute → FixedBiSourcePage 本系统分支挂 PageAiChatHost，或 withPageAiChat)，
 *       生产分析页签由 index.vue 的 PageAiScope 按当前页签放行。
 * 新加数据页忘了接，这里红。不在清单里的「数据与分析」项见 EXCLUDED，逐条写原因。
 */
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { groupedMenuConfig, type MenuItem } from '@/components/layout/menuConfig';

const SRC = resolve(__dirname, '../../../../..');
const read = (rel: string) => readFileSync(resolve(SRC, rel), 'utf8');
const ROUTER = ['router/index.ts', 'router/modules/smartbi.ts', 'router/modules/production-analytics.ts'].map(read).join('\n');

/** 「数据与分析」菜单路径 → 页面组件 (src 相对路径) */
const ANALYTICS_PAGES: Record<string, string> = {
  '/analytics/ai-reports': 'views/analytics/ai-reports/index.vue',
  '/analytics/indicators': 'views/indicator-center/IndicatorCenterDashboard.vue',
  '/smart-bi/dashboard': 'views/smart-bi/Dashboard.vue',
  '/analytics/alert-dashboard': 'views/analytics/AlertDashboard.vue',
  '/analytics/supply-chain': 'views/analytics/SupplyChainOverview.vue',
  '/warehouse/material-price-trend': 'views/warehouse/MaterialPriceTrendView.vue',
  '/production/cost-variance': 'views/finance/cost-variance/index.vue',
  '/production/cost-deviation-cases': 'views/finance/cost-deviation-cases/index.vue',
  '/production-analytics/cost-summary': 'views/production-analytics/M67CostSummary.vue',
  '/production-analytics/cost-by-product': 'views/production-analytics/ProductCostByProduct.vue',
  '/smart-bi/data-completeness': 'views/smart-bi/DataCompletenessView.vue',
  '/analytics/overview': 'views/analytics/index.vue',
  '/external-software': 'views/external-software/ExternalSoftwarePage.vue',
};

const EXCLUDED: Record<string, string> = {
  '/smart-bi/analysis': '本身就是 AI 问答页',
  '/smart-bi/analysis-hub': '经营分析自带 AnalysisChatPanel 抽屉 (BusinessAnalysisHub.aiDrawer.spec)',
  '/smart-bi/revenue-report': '餐饮专用 (hideForFactoryTypes FACTORY)，餐饮侧不碰',
  '/smart-bi/upload': '数据管理：上传工具，不是数据展示页',
  '/smart-bi/query-templates': '数据管理：模板配置',
  '/smart-bi/mapping-review': '数据管理：字段映射人工复核队列',
  '/smart-bi/food-kb-feedback': 'AI 运维 (admin)：反馈日志',
  '/smart-bi/fallback-log': 'AI 运维 (platform_admin)：追问日志',
  '/smart-bi/calibration': 'AI 运维 (platform_admin)：校准监控',
};

/** 生产分析 hub 的页签组件 (index.vue 里 PageAiScope 包住) */
const PRODUCTION_TABS: Record<string, string> = {
  'workshop-report': 'views/analytics/production-report/index.vue',
  'data-analysis': 'views/production-analytics/ProductionAnalysis.vue',
  'bom-achievement': 'views/production/BomAchievementView.vue',
  'process-io': 'views/production/ProcessIOComparison.vue',
  'labor-efficiency': 'views/production/labor-efficiency/index.vue',
  'yield-cost': 'views/production-analytics/M67YieldCost.vue',
};

function leaves(items: MenuItem[]): string[] {
  return items.flatMap((i) => (i.children?.length ? leaves(i.children) : [i.path]));
}

const registersContexts = (rel: string) => /\busePageAiContexts\s*\(/.test(read(rel));
const wrappedAtRoute = (rel: string) => {
  const importPath = `import('@/${rel}')`;
  return ROUTER.includes(`fixedBiRoute(() => ${importPath}`) || ROUTER.includes(`withPageAiChat(() => ${importPath}`);
};

describe('数据与分析：每个数据页都接了「问 AI」', () => {
  const group = groupedMenuConfig.find((g) => g.path === '#group/analytics');
  const menuPaths = leaves(group?.children ?? []);

  it('菜单里每一项要么在覆盖清单，要么写明了为什么不接', () => {
    expect(menuPaths.length).toBeGreaterThan(10);
    const unaccounted = menuPaths.filter((p) => !(p in ANALYTICS_PAGES) && !(p in EXCLUDED));
    expect(unaccounted).toEqual([]);
  });

  it.each(Object.entries(ANALYTICS_PAGES))('%s 交出上下文且路由层有抽屉', (_path, rel) => {
    expect(registersContexts(rel), `${rel} 没调 usePageAiContexts`).toBe(true);
    expect(wrappedAtRoute(rel), `${rel} 路由没套 fixedBiRoute / withPageAiChat`).toBe(true);
  });
});

describe('生产分析：六个页签都接了，且按当前页签放行', () => {
  const hub = read('views/production/analysis/index.vue');
  it('hub 本身在 fixedBiRoute 下', () => {
    expect(wrappedAtRoute('views/production/analysis/index.vue')).toBe(true);
  });
  it.each(Object.entries(PRODUCTION_TABS))('页签 %s', (tab, rel) => {
    expect(registersContexts(rel), `${rel} 没调 usePageAiContexts`).toBe(true);
    expect(hub).toContain(`<PageAiScope :active="activeTab === '${tab}'">`);
  });
});
