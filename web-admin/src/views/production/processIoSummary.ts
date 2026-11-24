/**
 * 工序投入产出对比 ·「工序汇总」页的单位显示与平均口径 (2026-11-12 网页验收两处修复)。
 *
 * 1) 单位: 后端用 'unitless' 作「没有单位」的占位 (新建工序默认写它), 页面曾原样显示「0.2 unitless」。
 *    没有单位如实写「无单位」, ⛔ 不猜成 kg。
 * 2) 转化率: 投入、产出单位不同 (kg → 盒) 或一侧混了几种单位时不相除 (后端给 null + 原因);
 *    平均转化率 / 平均损耗率只用能比的工序算, 并写明参与了几道。
 */

import { displayProcessUnit } from '@/utils/processSheetUnits';
import { useT } from '@/i18n-pilot/useT';

const { t } = useT();
const localize = t;

export type IncomparableReason = 'UNIT_MISMATCH' | 'MIXED_UNITS' | 'NO_UNIT' | 'NO_INPUT' | 'MISSING_WEIGHT' | 'NO_RECORDS';

export interface ProcessYieldAgg {
  processName: string;
  inputQuantity: number | null;   // 投入单位混杂时 null (合计不成立)
  outputQuantity: number | null;
  conversionRate: number | null;  // 后端已 0-100; 不可比为 null
  wastageRate: number | null;
  unit?: string | null;           // 旧字段, 同 inputUnit
  inputUnit?: string | null;
  outputUnit?: string | null;
  unitComparable: boolean;
  incomparableReason?: IncomparableReason | null;
  batchCount: number;
  /** 合计里来自加工环节记录 (processing_stage_records) 的条数; 旧后端无此字段。 */
  stageRecordCount?: number;
  recordCount?: number;
  inputRecordCount?: number;
  outputRecordCount?: number;
  knownInputQuantity?: number | null;
  knownOutputQuantity?: number | null;
  computable?: boolean;
  missingInput?: boolean;
  missingOutput?: boolean;
}

/** 'unitless' / 空串 / null 都算「没有单位」, 返回 null; 否则返回给用户看的单位 (box → 盒 等走 displayProcessUnit)。 */
export function realUnit(unit: string | null | undefined): string | null {
  const t = (unit ?? '').trim();
  if (!t || t.toLowerCase() === 'unitless') return null;
  return displayProcessUnit(t) || null;
}

/** 数量 + 单位。没有单位写「无单位」; 数量为 null (一侧单位混杂) 写「多种单位，未合计」。 */
export function formatQuantity(value: number | null | undefined, unit: string | null | undefined): string {
  if (value == null) return localize('production.processiosummary.text_f49833ffc312');
  const u = realUnit(unit);
  return u ? `${value} ${u}` : localize('production.processiosummary.text_79051ce5828c', { value });
}

/** 物料平衡表等只缺数量时显示「—」的场景用这个: 数量 null → 「—」。 */
export function formatQuantityOrDash(value: number | null | undefined, unit: string | null | undefined): string {
  return value == null ? '—' : formatQuantity(value, unit);
}

/** 转化率为空时给用户看的原因 (表格里代替「—」)。 */
export function incomparableLabel(row: Pick<ProcessYieldAgg, 'conversionRate' | 'incomparableReason'>): string {
  if (row.conversionRate != null) return '';
  switch (row.incomparableReason) {
    case 'UNIT_MISMATCH': return t('production.processiosummary.text_2148c9464e12');
    case 'MIXED_UNITS': return t('production.processiosummary.text_ccaade0d107d');
    case 'NO_UNIT': return t('production.processiosummary.text_f874da6a2294');
    case 'NO_INPUT': return t('production.processiosummary.text_8ecef15e05b4');
    case 'MISSING_WEIGHT': return t('production.processiosummary.text_7518b889a3f7');
    case 'NO_RECORDS': return t('production.processiosummary.text_891445424a11');
    default: return t('production.processiosummary.text_8c7e7435900e');
  }
}

export function calculationNote(row: ProcessYieldAgg): string {
  if (row.recordCount === 0) return t('production.processiosummary.text_891445424a11');
  if (row.missingInput && row.missingOutput) return t('production.processiosummary.text_44ef38653b55');
  if (row.missingOutput) {
    return row.outputRecordCount === 0 && row.inputRecordCount
      ? t('production.processiosummary.text_1cb85931b458', { count: row.inputRecordCount })
      : t('production.processiosummary.text_5ffb27037981');
  }
  if (row.missingInput) return t('production.processiosummary.text_87e2cd04686a');
  return incomparableLabel(row);
}

export function canCalculate(row: Pick<ProcessYieldAgg, 'computable' | 'conversionRate'>): boolean {
  return row.computable !== false && row.conversionRate != null;
}

export interface SummaryKpi {
  processCount: number;
  /** 参与平均的工序数 (转化率算得出来的)。 */
  comparableCount: number;
  /** comparableCount 为 0 时 null —— 不显示成 0%。 */
  avgConversion: number | null;
  avgWastage: number | null;
  lowEfficiencyCount: number;
}

export function summaryKpi(rows: ReadonlyArray<Pick<ProcessYieldAgg, 'computable' | 'conversionRate' | 'wastageRate'>>): SummaryKpi {
  const comparable = rows.filter(canCalculate);
  const n = comparable.length;
  const round1 = (v: number) => Math.round(v * 10) / 10;
  const withWastage = comparable.filter((r) => r.wastageRate != null);
  return {
    processCount: rows.length,
    comparableCount: n,
    avgConversion: n ? round1(comparable.reduce((s, r) => s + (r.conversionRate as number), 0) / n) : null,
    avgWastage: withWastage.length
      ? round1(withWastage.reduce((s, r) => s + (r.wastageRate as number), 0) / withWastage.length)
      : null,
    lowEfficiencyCount: comparable.filter((r) => (r.conversionRate as number) < 80).length,
  };
}

/** KPI 卡下方的平均口径。 */
export function averageScopeNote(kpi: Pick<SummaryKpi, 'processCount' | 'comparableCount'>): string {
  if (kpi.processCount === 0) return t('production.processiosummary.text_512189806291');
  if (kpi.comparableCount === 0) return t('production.processiosummary.text_8dcb6a3ffa96');
  return t('production.processiosummary.text_e4a965c32ae7', { count: kpi.comparableCount });
}
