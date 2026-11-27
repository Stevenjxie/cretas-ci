import type { TourStep } from './model';

export const customerTour = [
  // 经营驾驶舱
  { id: 'dashboard-kpi', route: '/smart-bi/dashboard', anchor: 'dashboard.kpi', focus: 'dashboard.revenue', requiresData: true, title: 'common.demoTour.steps.dashboard-kpi.title', bubble: 'common.demoTour.steps.dashboard-kpi.bubble' },
  { id: 'dashboard-insight', route: '/smart-bi/dashboard', anchor: 'dashboard.insight', focus: 'dashboard.finding', requiresData: true, title: 'common.demoTour.steps.dashboard-insight.title', bubble: 'common.demoTour.steps.dashboard-insight.bubble' },
  // 经营分析（合并后的经营分析入口）
  { id: 'business-trend', route: '/smart-bi/analysis-hub', query: { tab: 'trend' }, anchor: 'business.tabs', focus: 'business.trend', title: 'common.demoTour.steps.business-trend.title', bubble: 'common.demoTour.steps.business-trend.bubble' },
  { id: 'business-kpi', route: '/smart-bi/analysis-hub', query: { tab: 'kpi' }, anchor: 'business.tabs', focus: 'business.kpi', title: 'common.demoTour.steps.business-kpi.title', bubble: 'common.demoTour.steps.business-kpi.bubble' },
  // 生产
  { id: 'production-plan', route: '/production/plans', anchor: 'production.plans', focus: 'production.plan-search', title: 'common.demoTour.steps.production-plan.title', bubble: 'common.demoTour.steps.production-plan.bubble' },
  { id: 'production-report', route: '/production/approval', query: { tab: 'approval' }, anchor: 'production.reporting', focus: 'production.approval', title: 'common.demoTour.steps.production-report.title', bubble: 'common.demoTour.steps.production-report.bubble' },
  // 溯源
  { id: 'trace-query', route: '/production/traceability', anchor: 'trace.query', focus: 'trace.by-batch', title: 'common.demoTour.steps.trace-query.title', bubble: 'common.demoTour.steps.trace-query.bubble' },
  { id: 'trace-history', route: '/production/traceability', anchor: 'trace.recent', focus: 'trace.batch-number', requiresData: true, title: 'common.demoTour.steps.trace-history.title', bubble: 'common.demoTour.steps.trace-history.bubble' },
  // 质量
  { id: 'quality-release', route: '/quality/release', anchor: 'quality.release', focus: 'quality.release-records', action: 'click', title: 'common.demoTour.steps.quality-release.title', bubble: 'common.demoTour.steps.quality-release.bubble' },
  { id: 'quality-recall', route: '/quality/recalls', anchor: 'quality.recalls', focus: 'quality.recall-picker', title: 'common.demoTour.steps.quality-recall.title', bubble: 'common.demoTour.steps.quality-recall.bubble' },
  // 仓储
  { id: 'inventory-by-warehouse', route: '/warehouse/inventory-query', query: { tab: 'by-warehouse' }, anchor: 'inventory.tabs', focus: 'inventory.by-warehouse', title: 'common.demoTour.steps.inventory-by-warehouse.title', bubble: 'common.demoTour.steps.inventory-by-warehouse.bubble' },
  { id: 'inventory-by-batch', route: '/warehouse/inventory-query', query: { tab: 'batch' }, anchor: 'inventory.tabs', focus: 'inventory.by-batch', title: 'common.demoTour.steps.inventory-by-batch.title', bubble: 'common.demoTour.steps.inventory-by-batch.bubble' },
  // 数据与分析 · 进销存与物料
  { id: 'supply-overview', route: '/analytics/supply-chain', anchor: 'supply.overview', focus: 'supply.flow', title: 'common.demoTour.steps.supply-overview.title', bubble: 'common.demoTour.steps.supply-overview.bubble' },
  { id: 'supply-price', route: '/warehouse/material-price-trend', anchor: 'supply.price', focus: 'supply.price-filter', title: 'common.demoTour.steps.supply-price.title', bubble: 'common.demoTour.steps.supply-price.bubble' },
  // 销售与应收
  { id: 'sales-shipment', route: '/sales/shipments', anchor: 'sales.deliveries', focus: 'sales.formal', title: 'common.demoTour.steps.sales-shipment.title', bubble: 'common.demoTour.steps.sales-shipment.bubble' },
  { id: 'sales-receivable', route: '/finance/ar-ap', anchor: 'finance.receivables', focus: 'finance.refresh', title: 'common.demoTour.steps.sales-receivable.title', bubble: 'common.demoTour.steps.sales-receivable.bubble' },
  // 成本
  { id: 'cost-kpi', route: '/finance/costs', anchor: 'cost.kpi', focus: 'cost.transaction-count', requiresData: true, title: 'common.demoTour.steps.cost-kpi.title', bubble: 'common.demoTour.steps.cost-kpi.bubble' },
  { id: 'cost-detail', route: '/finance/costs', anchor: 'cost.detail', focus: 'cost.type-filter', title: 'common.demoTour.steps.cost-detail.title', bubble: 'common.demoTour.steps.cost-detail.bubble' },
  // 数字班组
  { id: 'crew-members', route: '/crew', anchor: 'crew.members', focus: 'crew.member-duty', requiresData: true, title: 'common.demoTour.steps.crew-members.title', bubble: 'common.demoTour.steps.crew-members.bubble' },
  { id: 'crew-ledger', route: '/crew', anchor: 'crew.links', focus: 'crew.ledger-link', title: 'common.demoTour.steps.crew-ledger.title', bubble: 'common.demoTour.steps.crew-ledger.bubble' },
  // 数据问答（合并后的 AI 问答 / 数据分析入口）
  { id: 'ask-input', route: '/smart-bi/analysis', query: { tab: 'query' }, anchor: 'ask.input', focus: 'ask.question', title: 'common.demoTour.steps.ask-input.title', bubble: 'common.demoTour.steps.ask-input.bubble', isolateTarget: true },
  { id: 'ask-examples', route: '/smart-bi/analysis', query: { tab: 'query' }, anchor: 'ask.examples', focus: 'ask.example-question', requiresData: true, title: 'common.demoTour.steps.ask-examples.title', bubble: 'common.demoTour.steps.ask-examples.bubble', isolateTarget: true },
  // 数据与分析 · 数据管理
  { id: 'data-import', route: '/smart-bi/upload', anchor: 'data.import', focus: 'data.template', title: 'common.demoTour.steps.data-import.title', bubble: 'common.demoTour.steps.data-import.bubble' },
  { id: 'data-quality', route: '/smart-bi/data-completeness', anchor: 'data.quality', focus: 'data.completeness-score', requiresData: true, title: 'common.demoTour.steps.data-quality.title', bubble: 'common.demoTour.steps.data-quality.bubble' },
] as const satisfies readonly TourStep[];
