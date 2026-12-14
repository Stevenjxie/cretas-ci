/**
 * 成本差异报表的显示文字 —— 页面与 Excel 导出共用这一份 (同一个数在两处必须是同一句话)。
 *
 * 有权限但缺数据的金额写「无法比较」(⛔ 不在前端补 0); 回料差 null 要看回料状态说清是
 * 「无回料」「内部转移」还是「无法比较」, 三者不是一回事。
 */
import { i18n } from '@/i18n';
import type {
  CostVarianceReport,
  PlanCostVariance,
  PlanCostVarianceLine,
  ReworkSource,
  ReworkStatus,
} from '@/api/costVariance';

export const INCOMPARABLE = '无法比较';
/** 无采购价权限时被隐藏的金额 (⛔ 不写成「无法比较」: 算得出, 只是你看不到)。 */
export const HIDDEN = '已隐藏';

export const hiddenCost = () => i18n.global.t('common.costVariance.hidden');

export function money(v: number | null | undefined, hidden = false): string {
  if (hidden) return hiddenCost();
  if (v == null) return i18n.global.t('common.costVariance.missing');
  const n = Number(v);
  return `${n < 0 ? '−' : ''}¥${Math.abs(n).toFixed(2)}`;
}

export function signedMoney(v: number | null | undefined, hidden = false): string {
  if (hidden) return hiddenCost();
  if (v == null) return i18n.global.t('common.costVariance.missing');
  const n = Number(v);
  return `${n > 0 ? '+' : n < 0 ? '−' : ''}¥${Math.abs(n).toFixed(2)}`;
}

export function rate(v: number | null | undefined, hidden = false): string {
  if (hidden) return hiddenCost();
  return v == null ? i18n.global.t('common.costVariance.missing') : `${Number(v) > 0 ? '+' : ''}${Number(v).toFixed(2)}%`;
}

export function qty(v: number | null | undefined, unit?: string | null): string {
  return v == null ? '—' : `${Number(Number(v).toFixed(4))}${unit ? ` ${unit}` : ''}`;
}

/** 回料差: 有数写数; null 时按状态说清是没有回料、内部转移还是算不出。 */
export function reworkVarianceText(v: number | null | undefined, status?: ReworkStatus | null, masked?: boolean, hidden = false): string {
  if (hidden) return hiddenCost();
  if (v != null) return signedMoney(v);
  // 只有真算得出的 (COMPARABLE) 才是「隐藏」; 无法比较就是无法比较, ⛔ 不暗示有个数被藏起来
  if (masked && status === 'COMPARABLE') return HIDDEN;
  switch (status) {
    case 'NONE': return '无回料';
    case 'INTERNAL_ONLY': return '内部转移 (不另计)';
    case 'INCOMPARABLE': return i18n.global.t('common.costVariance.missing');
    default: return '无可比回料';
  }
}

export const STATUS_LABEL: Record<PlanCostVarianceLine['status'], string> = {
  COMPARABLE: '可比',
  PARTIAL: '部分可比',
  INCOMPARABLE: INCOMPARABLE,
  INTERNAL: '内部转移',
};

export const LINE_TYPE_LABEL: Record<PlanCostVarianceLine['lineType'], string> = {
  MATERIAL: '配方物料',
  SUBSTITUTE: '替代料',
  UNPLANNED: '计划外',
  LABOR: '人工',
  REWORK: '回料',
  REWORK_OUTPUT: '回料转出',
};

export const CATEGORY_LABEL: Record<string, string> = {
  RAW: '主料', AUXILIARY: '辅料', PACKAGING: '包材', SEASONING: '调料',
};

export function snapshotPriceText(line: PlanCostVarianceLine, priceMasked: boolean): string {
  if (line.lineType === 'REWORK' || line.lineType === 'REWORK_OUTPUT') {
    return line.standardQuantity == null ? '—' : '配方不含回料';
  }
  return line.snapshotUnitPrice == null
    ? (priceMasked ? '—' : '无单价')
    : `¥${Number(line.snapshotUnitPrice).toFixed(4)}/${line.priceUnit || ''}`;
}

export function actualPriceText(line: PlanCostVarianceLine): string {
  if (line.actualUnitPrice == null) return '—';
  const unit = (line.lineType === 'REWORK' || line.lineType === 'REWORK_OUTPUT') && line.priceUnit ? `/${line.priceUnit}` : '';
  return `¥${Number(line.actualUnitPrice).toFixed(4)}${unit}`;
}

/** 「用量差 / 替代料差 / 人工差 / 回料差」那一列。 */
export function lineVarianceText(line: PlanCostVarianceLine, priceMasked = false, hidden = false): string {
  if (hidden) return hiddenCost();
  const reworkMasked = priceMasked && line.status === 'COMPARABLE' && line.reworkVariance == null;
  switch (line.lineType) {
    case 'LABOR': return signedMoney(line.laborVariance);
    case 'SUBSTITUTE': return `替代 ${signedMoney(line.substituteVariance)}`;
    case 'UNPLANNED': return INCOMPARABLE;
    case 'REWORK':
      if (line.status === 'INTERNAL') return '内部转移';
      return `回料 ${reworkMasked ? HIDDEN : signedMoney(line.reworkVariance)}`;
    case 'REWORK_OUTPUT':
      return `转出 ${reworkMasked ? HIDDEN : signedMoney(line.reworkVariance)}`;
    default: return signedMoney(line.usageVariance);
  }
}

/** 回料来源: 「计划号 批次号 数量」, 来自追溯边; 对不上 / 没有边时附提示。 */
export function reworkSourcesText(sources: ReworkSource[] | undefined | null, note?: string | null): string {
  const text = (sources ?? [])
    .map((s) => `${s.producerPlanNumber || s.producerPlanId || '未知计划'} ${s.producerBatchNumber || ''} ${qty(s.quantity, s.unit)}`.trim())
    .join('；');
  return [text, note || ''].filter(Boolean).join('；');
}

/** 计划表里回料一格的副行: 回投 / 转出的量。 */
export function reworkQuantityLine(p: { reworkQuantityText?: string | null; reworkOutputQuantityText?: string | null }): string {
  return [p.reworkQuantityText ? `回投 ${p.reworkQuantityText}` : '', p.reworkOutputQuantityText ? `转出 ${p.reworkOutputQuantityText}` : '']
    .filter(Boolean).join('，');
}

function lineName(line: PlanCostVarianceLine): string {
  return line.materialName || line.materialTypeId || '—';
}

function lineTypeText(line: PlanCostVarianceLine): string {
  const type = LINE_TYPE_LABEL[line.lineType] ?? line.lineType;
  const category = line.materialCategory ? ` · ${CATEGORY_LABEL[line.materialCategory] || line.materialCategory}` : '';
  return `${type}${category}`;
}

export type SheetRow = (string | number)[];

/** 期间汇总 + 各计划摘要 (导出用, 与页面同一套文字)。 */
export function buildPeriodRows(report: CostVarianceReport, range: [string, string]): SheetRow[] {
  const rows: SheetRow[] = [
    ['成本差异报表', `${range[0]} 至 ${range[1]}`],
    ['口径', report.standardCostBasis || '标准成本 = 计划锁定配方的标准用量 × 开计划时物料单价快照'],
  ];
  if (report.comparabilityReason) rows.push(['说明', report.comparabilityReason]);
  if (report.processSecretNote) rows.push(['说明', report.processSecretNote]);
  rows.push(
    [],
    ['标准成本（可比部分）', money(report.totalBomCost, report.amountsHidden)],
    ['差异', signedMoney(report.totalVariance, report.amountsHidden), rate(report.totalVarianceRate, report.amountsHidden)],
    ['价格差', signedMoney(report.priceVariance, report.amountsHidden)],
    ['用量差', signedMoney(report.usageVariance, report.amountsHidden)],
    ['替代料差', signedMoney(report.substituteVariance, report.amountsHidden)],
    ['人工差', signedMoney(report.laborVariance, report.amountsHidden)],
    ['回料差', reworkVarianceText(report.reworkVariance, report.reworkStatus, false, report.amountsHidden), report.reworkSummary || ''],
    ['期间实际总成本（全部批次）', money(report.totalActualCost, report.amountsHidden)],
    [],
    ['计划', '产品', '标准成本', '实际成本', '差异', '差异率', '价格差', '用量差', '人工差', '回料差', '回料量', '回料说明', '说明'],
  );
  for (const p of report.planVariances ?? []) {
    rows.push([
      p.planNumber || p.planId,
      p.productName || p.productTypeId || '—',
      money(p.standardCost, report.amountsHidden || p.amountsHidden),
      money(p.actualCost, report.amountsHidden || p.amountsHidden),
      signedMoney(p.totalVariance, report.amountsHidden || p.amountsHidden),
      rate(p.varianceRate, report.amountsHidden || p.amountsHidden),
      signedMoney(p.priceVariance, report.amountsHidden || p.amountsHidden),
      signedMoney(p.usageVariance, report.amountsHidden || p.amountsHidden),
      signedMoney(p.laborVariance, report.amountsHidden || p.amountsHidden),
      reworkVarianceText(p.reworkVariance, p.reworkStatus, p.reworkPriceMasked, report.amountsHidden || p.amountsHidden),
      reworkQuantityLine(p) || '—',
      p.recoveredMaterialNote || '',
      p.comparabilityReason || '全部可比',
    ]);
  }
  return rows;
}

/** 单计划逐项明细 (导出用, 与明细抽屉同一套文字)。 */
export function buildPlanRows(detail: PlanCostVariance): SheetRow[] {
  const rows: SheetRow[] = [
    ['成本差异明细', detail.planNumber || detail.planId],
    ['产品', detail.productName || detail.productTypeId || '—'],
    ['产量', `${qty(detail.outputQuantity, detail.outputUnit)}${detail.outputKg != null ? `（${qty(detail.outputKg, 'kg')}）` : ''}`],
    ['单价快照时间', detail.snapshotCapturedAt ? detail.snapshotCapturedAt.replace('T', ' ').slice(0, 19) : '无快照'],
  ];
  if (detail.comparabilityReason) rows.push(['说明', detail.comparabilityReason]);
  if (detail.priceMasked) rows.push(['说明', i18n.global.t('common.costVariance.price')]);
  if (detail.amountsHidden) rows.push(['说明', i18n.global.t('common.costVariance.cost')]);
  rows.push(
    [],
    ['标准成本', money(detail.standardCost, detail.amountsHidden)],
    ['实际成本', money(detail.actualCost, detail.amountsHidden)],
    ['差异', signedMoney(detail.totalVariance, detail.amountsHidden), rate(detail.varianceRate, detail.amountsHidden)],
    ['价格差', signedMoney(detail.priceVariance, detail.amountsHidden)],
    ['用量差', signedMoney(detail.usageVariance, detail.amountsHidden)],
    ['替代料差', signedMoney(detail.substituteVariance, detail.amountsHidden)],
    ['人工差', signedMoney(detail.laborVariance, detail.amountsHidden)],
    ['回料差', reworkVarianceText(detail.reworkVariance, detail.reworkStatus, detail.reworkPriceMasked, detail.amountsHidden)],
    ['回料说明', detail.recoveredMaterialNote || ''],
    [],
    ['项目', '类型', '开计划时单价', '标准用量', '实际用量', '实际单价', '标准金额', '实际金额', '价格差',
      '用量差 / 替代料差 / 人工差 / 回料差', '状态', '原因', '回料来源'],
  );
  for (const line of detail.lines) {
    rows.push([
      lineName(line),
      lineTypeText(line),
      snapshotPriceText(line, detail.priceMasked),
      qty(line.standardQuantity, line.lineType === 'LABOR' ? 'kg 成品' : line.priceUnit),
      qty(line.actualQuantity, line.priceUnit),
      actualPriceText(line),
      line.standardAmount == null ? '—' : money(line.standardAmount),
      line.actualAmount == null ? '—' : money(line.actualAmount),
      line.lineType === 'LABOR' || line.lineType === 'REWORK' || line.lineType === 'REWORK_OUTPUT' ? '—' : signedMoney(line.priceVariance, detail.amountsHidden),
      lineVarianceText(line, detail.priceMasked, detail.amountsHidden),
      STATUS_LABEL[line.status] ?? line.status,
      (line.reasons ?? []).join('；'),
      reworkSourcesText(line.reworkSources, line.reworkSourcesNote),
    ]);
  }
  return rows;
}
