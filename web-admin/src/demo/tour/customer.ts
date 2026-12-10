import { smartBiPaths } from '@/router/smartBiNavigation';
import type { TourStep } from './model';

type SceneStep = Omit<TourStep, 'scene' | 'route' | 'title' | 'bubble'> & { route?: string };

function scene(name: string, route: string, steps: readonly SceneStep[]): TourStep[] {
  return steps.map(step => ({
    ...step,
    scene: name,
    route: step.route ?? route,
    focus: step.focus ?? step.anchor,
    title: `common.demoTour.steps.${step.id}.title`,
    bubble: `common.demoTour.steps.${step.id}.bubble`,
  }));
}

export const customerTour: readonly TourStep[] = [
  ...scene('production', '/production/plans', [
    { id: 'plan-create', anchor: 'production.create', kind: 'transition', action: { type: 'click' } },
    { id: 'plan-product', anchor: 'production.product-picker', kind: 'transition', action: { type: 'click' } },
    { id: 'plan-type', anchor: 'production.product-search', highlightWith: 'production.product-label', bubbleSide: 'left', kind: 'read', action: { type: 'type', from: 'production.product-name', text: '', prefixLength: 2 } },
    { id: 'plan-close-picker', anchor: 'production.product-picker', kind: 'transition', action: { type: 'click' } },
    { id: 'plan-date', anchor: 'production.date', kind: 'read', action: { type: 'select', nextDate: true } },
    { id: 'plan-save', anchor: 'production.save', kind: 'read' },
    { id: 'plan-cancel', anchor: 'production.cancel', kind: 'transition', action: { type: 'click' } },
  ]),
  ...scene('trace', '/production/traceability', [
    { id: 'trace-type', anchor: 'trace.input', dataAnchor: 'trace.recent', requiresData: true, kind: 'read', action: { type: 'type', text: '', from: 'trace.batch-number' } },
    { id: 'trace-search', anchor: 'trace.search', kind: 'transition', action: { type: 'click' } },
    { id: 'trace-node', anchor: 'trace.node', kind: 'read', action: { type: 'click' } },
    { id: 'trace-detail', inspectData: true, anchor: 'trace.node-detail', kind: 'read', action: { type: 'scroll' } },
  ]),
  ...scene('inventory', '/warehouse/inventory-query', [
    { id: 'inventory-filter', query: { tab: 'batch' }, anchor: 'inventory.status-menu', kind: 'transition', action: { type: 'click' } },
    { id: 'inventory-option', anchor: 'inventory.available', kind: 'read', action: { type: 'select' } },
    { id: 'inventory-sort', anchor: 'inventory.sort', kind: 'read', action: { type: 'click' } },
    { id: 'inventory-open', anchor: 'inventory.detail', dataAnchor: 'inventory.results', requiresData: true, kind: 'transition', action: { type: 'click' } },
    { id: 'inventory-detail', inspectData: true, anchor: 'inventory.detail-heading', kind: 'read' },
  ]),
  ...scene('sales', '/sales/shipments', [
    { id: 'sales-order', anchor: 'sales.open-order', dataAnchor: 'sales.orders-data', requiresData: true, kind: 'transition', action: { type: 'click' } },
    { id: 'sales-delivery', route: '/sales/orders/:id', inspectData: true, anchor: 'sales.delivery-tab', kind: 'read', action: { type: 'click' } },
    { id: 'sales-payment', route: '/sales/orders/:id', inspectData: true, anchor: 'sales.payment-tab', kind: 'read', action: { type: 'click' } },
  ]),
  ...scene('quality', '/quality/release', [
    { id: 'quality-open', anchor: 'quality.open-record', dataAnchor: 'quality.pending-data', requiresData: true, kind: 'read', action: { type: 'click' } },
    { id: 'quality-cancel', anchor: 'quality.cancel-record', kind: 'transition', action: { type: 'click' } },
    { id: 'quality-records', inspectData: true, anchor: 'quality.release-records', kind: 'read', action: { type: 'click' } },
  ]),
  ...scene('bi', smartBiPaths.overview, [
    { id: 'bi-period', anchor: 'dashboard.period', kind: 'transition', action: { type: 'click' } },
    { id: 'bi-hover', inspectData: true, anchor: 'dashboard.chart', focus: 'dashboard.chart-point', bubbleSide: 'left', dataAnchor: 'dashboard.period', requiresData: true, kind: 'read', action: { type: 'hover' } },
    { id: 'bi-analysis', inspectData: true, anchor: 'dashboard.analysis', dataAnchor: 'dashboard.insight', requiresData: true, kind: 'read', action: { type: 'click' } },
  ]),
  ...scene('cost', '/finance/costs', [
    { id: 'cost-query', anchor: 'cost.search', kind: 'transition', action: { type: 'click' } },
    { id: 'cost-count', anchor: 'cost.kpi', inspectData: true, requiresData: true, focus: 'cost.transaction-count', kind: 'read' },
  ]),
  ...scene('ask', '/smart-bi/analysis', [
    { id: 'ask-type', anchor: 'ask.input', query: { tab: 'query' }, isolateTarget: true, focus: 'ask.question', kind: 'read', action: { type: 'type', text: 'common.demoTour.questionExample' } },
    { id: 'ask-review', anchor: 'ask.input', isolateTarget: true, focus: 'ask.question', kind: 'read' },
  ]),
];
