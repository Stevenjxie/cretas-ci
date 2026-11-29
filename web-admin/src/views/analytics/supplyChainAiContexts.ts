import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { plainNumber, summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { QuantitySummary } from './quantitySummary';
import type { ListSource } from './supplyChainInsight';
import { i18n } from '@/i18n';

export interface SupplyChainAiInput {
  loaded: boolean;
  loading: boolean;
  dateRange: readonly [string, string] | null;
  canViewPrice: boolean;
  canViewPurchasePrice: boolean;
  summary: {
    purchaseTotal: number | null;
    receivedQuantity: number;
    consumedQuantity: QuantitySummary;
    productionBatches: number;
    finishedGoods: QuantitySummary;
    salesTotal: number;
  };
  sources: { purchase: ListSource | null; material: ListSource; batches: ListSource; sales: ListSource };
  purchaseOrders: ReadonlyArray<{ orderNumber: string; supplierName: string; totalAmount: number | null; status: string }>;
  materialBatches: ReadonlyArray<{ batchNumber: string; materialName: string | null; receiptQuantity: number | null; unit: string | null; status: string }>;
  productionBatches: ReadonlyArray<{ batchNumber: string; productTypeName: string; plannedQuantity: number; actualQuantity: number | null; unit?: string | null; status: string }>;
  salesOrders: ReadonlyArray<{ orderNumber: string; customerName: string; totalAmount: number; status: string }>;
  statusText: { purchase: (s: string) => string; material: (s: string) => string; production: (s: string) => string; sales: (s: string) => string };
}

const n = (v: number, digits = 2) => plainNumber(v, digits);
const qtyText = (q: QuantitySummary) => (q.value !== null ? `${n(q.value)}${q.unit ?? ''}`
  : q.reason === 'mixed-units' ? '多单位，不能相加' : q.reason === 'missing-unit' ? '单位缺失，不能汇总' : '数据异常');
const partial = (s: ListSource) => (s.total > s.listed ? `（只取了前 ${s.listed} 条，共 ${s.total} 条）` : '');

/**
 * 进销存闭环总览「问 AI」上下文。读不到的环节写「读取失败」⛔ 不写 0;
 * 采购金额跟 canViewPurchasePrice、销售额跟 canViewPrice, 与页面卡片 / 列同一开关。
 */
export function buildSupplyChainAiContexts(input: SupplyChainAiInput): AnalysisChartContext[] {
  const dataScope = input.dateRange?.[0] ? `${input.dateRange[0]} 至 ${input.dateRange[1]}` : '未选日期（各列表最近记录）';
  if (!input.loaded) {
    return [{ key: 'supply-chain-flow', title: i18n.global.t('common.pageAiCtx.supplyChainFlow'), dataSummary: '尚未加载', dataScope, unavailableMetrics: ['全部环节'] }];
  }
  const { summary: s, sources } = input;
  const unavailableMetrics: string[] = [];
  const parts: string[] = [];
  if (input.canViewPurchasePrice && sources.purchase) {
    if (!sources.purchase.ok) { parts.push('采购总额 读取失败'); unavailableMetrics.push('采购总额'); }
    else if (s.purchaseTotal === null) { parts.push('采购总额 —（有单据金额不可见）'); unavailableMetrics.push('采购总额'); }
    else parts.push(`采购总额 ¥${n(s.purchaseTotal)}${partial(sources.purchase)}`);
  }
  if (sources.material.ok) parts.push(`入库批次 ${n(s.receivedQuantity, 0)} 批`);
  else { parts.push('入库批次 读取失败'); unavailableMetrics.push('入库批次'); }
  if (sources.batches.ok) {
    parts.push(`领用数量 ${qtyText(s.consumedQuantity)}${partial(sources.batches)}`, `生产批次 ${n(s.productionBatches, 0)} 批`, `成品数量 ${qtyText(s.finishedGoods)}${partial(sources.batches)}`);
  } else {
    parts.push('领用 / 生产 / 成品 读取失败');
    unavailableMetrics.push('领用数量', '生产批次', '成品数量');
  }
  if (input.canViewPrice) {
    if (sources.sales.ok) parts.push(`出库/销售额 ¥${n(s.salesTotal)}${partial(sources.sales)}`);
    else { parts.push('出库/销售额 读取失败'); unavailableMetrics.push('出库/销售额'); }
  }
  const contexts: AnalysisChartContext[] = [{ key: 'supply-chain-flow', title: i18n.global.t('common.pageAiCtx.supplyChainFlow'), dataSummary: parts.join('；'), dataScope, unavailableMetrics }];

  if (sources.purchase?.ok) {
    contexts.push({
      key: 'purchase-orders',
      title: i18n.global.t('common.pageAiCtx.purchaseOrders'),
      dataSummary: summarizeRows(input.purchaseOrders, (o) => `${o.orderNumber} ${o.supplierName}${input.canViewPurchasePrice ? ` ${o.totalAmount == null ? '—' : `¥${n(o.totalAmount)}`}` : ''} ${input.statusText.purchase(o.status)}`, 8) || '没有采购订单',
      dataScope,
    });
  }
  if (sources.material.ok) {
    contexts.push({
      key: 'material-receipts',
      title: i18n.global.t('common.pageAiCtx.inboundRecords'),
      dataSummary: summarizeRows(input.materialBatches, (b) => `${b.batchNumber} ${b.materialName ?? '—'} ${b.receiptQuantity == null ? '—' : n(b.receiptQuantity, 1)}${b.unit ? ` ${b.unit}` : ''} ${input.statusText.material(b.status)}`, 8) || '没有入库记录',
      dataScope,
    });
  }
  if (sources.batches.ok) {
    contexts.push({
      key: 'production-batches',
      title: i18n.global.t('common.pageAiCtx.productionBatches'),
      dataSummary: summarizeRows(input.productionBatches, (b) => `${b.batchNumber} ${b.productTypeName || '—'} 计划 ${b.plannedQuantity ?? '-'}${b.unit ? ` ${b.unit}` : ''} 实际 ${b.actualQuantity ?? '-'}${b.actualQuantity != null && b.unit ? ` ${b.unit}` : ''} ${input.statusText.production(b.status)}`, 8) || '没有生产批次',
      dataScope,
    });
  }
  if (sources.sales.ok) {
    contexts.push({
      key: 'sales-orders',
      title: i18n.global.t('common.pageAiCtx.outboundSales'),
      dataSummary: summarizeRows(input.salesOrders, (o) => `${o.orderNumber} ${o.customerName}${input.canViewPrice ? ` ¥${n(o.totalAmount)}` : ''} ${input.statusText.sales(o.status)}`, 8) || '没有销售订单',
      dataScope,
    });
  }
  return contexts;
}
