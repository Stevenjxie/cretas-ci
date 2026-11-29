import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';

export interface MaterialPriceAiMaterial {
  id: string;
  name: string;
  category?: string;
  unit?: string;
  movingAvgPrice?: number;
  unitPrice?: number;
  currentStock?: number;
  totalStock?: number;
}

export interface MaterialPriceAiBatch {
  unitPrice: number | null;
  receiptDate: string;
}

export interface MaterialPriceAiBlacklakeRow {
  name: string;
  unit: string;
  amount: number;
  points: ReadonlyArray<{ issueDate: string; effectiveUnitPrice: number | null }>;
  warning: boolean;
}

export interface MaterialPriceTrendAiInput {
  titles: { list: string; blacklake: string; batchTrend: string };
  canViewPrice: boolean;
  loading: boolean;
  /** 本系统物料读取失败的原因 (页面同时弹错)。 */
  error: string;
  /** 黑湖领料价模式: 有值时页面只显示黑湖那张卡。 */
  blacklake: { month: string; rows: readonly MaterialPriceAiBlacklakeRow[] } | null;
  blacklakeError: boolean;
  materials: readonly MaterialPriceAiMaterial[];
  keyword: string;
  /** 已展开并读到批次的物料 (materialId → 批次, 按入库日升序)。 */
  expandedBatches: Readonly<Record<string, readonly MaterialPriceAiBatch[]>>;
}

const price = (v: number | null | undefined) => (v == null ? '-' : `¥${Number(v).toFixed(2)}`);

/** 物料价格趋势页「问 AI」上下文; 无价格权限时只交物料与库存, 一个价格都不带。 */
export function buildMaterialPriceTrendAiContexts(input: MaterialPriceTrendAiInput): AnalysisChartContext[] {
  if (input.blacklake && input.canViewPrice) {
    const { month, rows } = input.blacklake;
    const dataSummary = rows.length ? summarizeRows(rows, (row) => {
      const pts = row.points.filter((p) => p.effectiveUnitPrice != null);
      const first = pts[0];
      const last = pts[pts.length - 1];
      const trend = first && last ? `，单价 ${first.issueDate} ${first.effectiveUnitPrice} → ${last.issueDate} ${last.effectiveUnitPrice} 元/${row.unit}（${pts.length} 个点）` : '，无有效单价';
      return `${row.name} 领料金额 ${price(row.amount)}${trend}${row.warning ? '，单价异常偏低需核对' : ''}`;
    }, 10) : '该月没有领料记录';
    return [{ key: 'blacklake-material-price', title: input.titles.blacklake, dataSummary, dataScope: `领料月份 ${month || '—'}` }];
  }

  const contexts: AnalysisChartContext[] = [];
  const scope = input.keyword ? `搜索「${input.keyword}」` : '全部在用物料';
  let listSummary: string;
  if (input.error) listSummary = `读取失败：${input.error}`;
  else if (input.loading && !input.materials.length) listSummary = '尚未加载';
  else if (!input.materials.length) listSummary = '没有物料';
  else {
    listSummary = `共 ${input.materials.length} 种。` + summarizeRows(input.materials, (m) => {
      const stock = m.currentStock ?? m.totalStock;
      const parts = [`${m.name}${m.category ? `（${m.category}）` : ''}`];
      if (input.canViewPrice) parts.push(`均价 ${price(m.movingAvgPrice ?? m.unitPrice)}`, `最新单价 ${price(m.unitPrice)}`);
      parts.push(`库存 ${stock == null ? '-' : `${stock}${m.unit ? ` ${m.unit}` : ''}`}`);
      return parts.join(' ');
    }, 12);
  }
  contexts.push({
    key: 'material-list',
    title: input.titles.list,
    dataSummary: (input.blacklakeError ? '黑湖领料价读取失败，以下为本系统物料；' : '') + listSummary,
    dataScope: scope,
    unavailableMetrics: input.canViewPrice ? [] : ['单价（无价格查看权限）'],
  });

  if (input.canViewPrice) {
    const charted = input.materials
      .map((m) => ({ m, pts: (input.expandedBatches[m.id] ?? []).filter((b) => b.unitPrice != null && b.unitPrice > 0) }))
      .filter(({ m }) => input.expandedBatches[m.id] !== undefined);
    if (charted.length) {
      contexts.push({
        key: 'material-batch-price-trend',
        title: input.titles.batchTrend,
        dataSummary: summarizeRows(charted, ({ m, pts }) => (pts.length
          ? `${m.name}：${pts.map((b) => `${(b.receiptDate || '').slice(0, 10)} ${price(b.unitPrice)}`).slice(-8).join('，')}`
          : `${m.name}：没有带单价的入库批次`), 4),
        dataScope: '已展开的物料，按入库日',
      });
    }
  }
  return contexts;
}
