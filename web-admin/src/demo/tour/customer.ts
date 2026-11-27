import type { TourStep } from './model';

export const customerTour = [
  // 经营驾驶舱
  { id: 'dashboard-kpi', route: '/smart-bi/dashboard', anchor: 'dashboard.kpi', title: 'common.demoTour.steps.dashboard-kpi.title', bubble: 'common.demoTour.steps.dashboard-kpi.bubble' },
  { id: 'dashboard-insight', route: '/smart-bi/dashboard', anchor: 'dashboard.insight', title: 'common.demoTour.steps.dashboard-insight.title', bubble: 'common.demoTour.steps.dashboard-insight.bubble' },
  // 经营分析（合并后的经营分析入口）
  { id: 'business-trend', route: '/smart-bi/analysis-hub', query: { tab: 'trend' }, anchor: 'business.tabs', title: 'common.demoTour.steps.business-trend.title', bubble: 'common.demoTour.steps.business-trend.bubble' },
  { id: 'business-kpi', route: '/smart-bi/analysis-hub', query: { tab: 'kpi' }, anchor: 'business.tabs', title: 'common.demoTour.steps.business-kpi.title', bubble: 'common.demoTour.steps.business-kpi.bubble' },
  // 生产
  { id: 'production-plan', route: '/production/plans', anchor: 'production.plans', title: 'common.demoTour.steps.production-plan.title', bubble: 'common.demoTour.steps.production-plan.bubble' },
  { id: 'production-report', route: '/production/approval', query: { tab: 'approval' }, anchor: 'production.reporting', title: 'common.demoTour.steps.production-report.title', bubble: 'common.demoTour.steps.production-report.bubble' },
  // 溯源
  { id: 'trace-query', route: '/production/traceability', anchor: 'trace.query', title: 'common.demoTour.steps.trace-query.title', bubble: 'common.demoTour.steps.trace-query.bubble' },
  { id: 'trace-history', route: '/production/traceability', anchor: 'trace.recent', title: 'common.demoTour.steps.trace-history.title', bubble: 'common.demoTour.steps.trace-history.bubble' },
  // 质量
  { id: 'quality-release', route: '/quality/release', anchor: 'quality.release', title: 'common.demoTour.steps.quality-release.title', bubble: 'common.demoTour.steps.quality-release.bubble' },
  { id: 'quality-recall', route: '/quality/recalls', anchor: 'quality.recalls', title: 'common.demoTour.steps.quality-recall.title', bubble: 'common.demoTour.steps.quality-recall.bubble' },
  // 仓储
  { id: 'inventory-by-warehouse', route: '/warehouse/inventory-query', query: { tab: 'by-warehouse' }, anchor: 'inventory.tabs', title: 'common.demoTour.steps.inventory-by-warehouse.title', bubble: 'common.demoTour.steps.inventory-by-warehouse.bubble' },
  { id: 'inventory-by-batch', route: '/warehouse/inventory-query', query: { tab: 'batch' }, anchor: 'inventory.tabs', title: 'common.demoTour.steps.inventory-by-batch.title', bubble: 'common.demoTour.steps.inventory-by-batch.bubble' },
  // 数据与分析 · 进销存与物料
  { id: 'supply-overview', route: '/analytics/supply-chain', anchor: 'supply.overview', title: 'common.demoTour.steps.supply-overview.title', bubble: 'common.demoTour.steps.supply-overview.bubble' },
  { id: 'supply-price', route: '/warehouse/material-price-trend', anchor: 'supply.price', title: 'common.demoTour.steps.supply-price.title', bubble: 'common.demoTour.steps.supply-price.bubble' },
  // 销售与应收
  { id: 'sales-shipment', route: '/sales/shipments', anchor: 'sales.deliveries', title: 'common.demoTour.steps.sales-shipment.title', bubble: 'common.demoTour.steps.sales-shipment.bubble' },
  { id: 'sales-receivable', route: '/finance/ar-ap', anchor: 'finance.receivables', title: 'common.demoTour.steps.sales-receivable.title', bubble: 'common.demoTour.steps.sales-receivable.bubble' },
  // 成本
  { id: 'cost-kpi', route: '/finance/costs', anchor: 'cost.kpi', title: 'common.demoTour.steps.cost-kpi.title', bubble: 'common.demoTour.steps.cost-kpi.bubble' },
  { id: 'cost-detail', route: '/finance/costs', anchor: 'cost.detail', title: 'common.demoTour.steps.cost-detail.title', bubble: 'common.demoTour.steps.cost-detail.bubble' },
  // 数字班组
  { id: 'crew-members', route: '/crew', anchor: 'crew.members', title: 'common.demoTour.steps.crew-members.title', bubble: 'common.demoTour.steps.crew-members.bubble' },
  { id: 'crew-ledger', route: '/crew/ledger', anchor: 'crew.ledger', title: 'common.demoTour.steps.crew-ledger.title', bubble: 'common.demoTour.steps.crew-ledger.bubble' },
  // 数据问答（合并后的 AI 问答 / 数据分析入口）
  { id: 'ask-input', route: '/smart-bi/analysis', query: { tab: 'query' }, anchor: 'ask.input', title: 'common.demoTour.steps.ask-input.title', bubble: 'common.demoTour.steps.ask-input.bubble', isolateTarget: true },
  { id: 'ask-examples', route: '/smart-bi/analysis', query: { tab: 'query' }, anchor: 'ask.input', title: 'common.demoTour.steps.ask-examples.title', bubble: 'common.demoTour.steps.ask-examples.bubble', isolateTarget: true },
  // 数据与分析 · 数据管理
  { id: 'data-import', route: '/smart-bi/upload', anchor: 'data.import', title: 'common.demoTour.steps.data-import.title', bubble: 'common.demoTour.steps.data-import.bubble' },
  { id: 'data-quality', route: '/smart-bi/data-completeness', anchor: 'data.quality', title: 'common.demoTour.steps.data-quality.title', bubble: 'common.demoTour.steps.data-quality.bubble' },
] as const satisfies readonly TourStep[];
