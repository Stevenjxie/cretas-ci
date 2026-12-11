import type {
  ExternalCostAlert, ExternalCostData, ExternalMaterialIssue, ExternalProductionData, ExternalProductionRow, ExternalWorkOrderCost,
} from '@/api/smartbi/factoryGold';
import type { FactoryAnalysisPointFocus } from '@/api/smartbi/factory-analysis';
import type { ChartPoint, DrillTable } from './chartFocus';

import { localeNumber } from '@/i18n/format';
import { defaultLocale } from '@/i18n/localeRegistry';
import { useT } from '@/i18n-pilot/useT';

const { t, zh } = useT();
const bi = (key: string, values?: Record<string, string | number>) => t(`common.blacklakeFixed.${key}`, values);
const finishedStage = zh('common.blacklakeFixed.chart.finishedStage');

type Metric = 'finished' | 'products' | 'quality' | 'stages' | 'cost' | 'materials' | 'issuePrice';
interface Module {
  titleKey: string;
  metrics: readonly Metric[];
  missingKey?: string;
}

export const BLACKLAKE_MODULES = {
  summary: { titleKey: 'common.blacklakeFixed.module.overview', metrics: ['finished', 'products', 'cost', 'quality', 'materials'] },
  dashboard: { titleKey: 'common.blacklakeFixed.module.dashboard', metrics: ['finished', 'products', 'cost', 'quality'] },
  overview: { titleKey: 'common.blacklakeFixed.module.overview', metrics: ['finished', 'quality', 'cost', 'materials'] },
  report: { titleKey: 'common.blacklakeFixed.module.report', metrics: ['finished', 'products', 'quality', 'cost', 'materials'] },
  finance: { titleKey: 'common.blacklakeFixed.module.finance', metrics: ['cost'], missingKey: 'gap.finance' },
  sales: { titleKey: 'common.blacklakeFixed.module.sales', metrics: [], missingKey: 'gap.sales' },
  trend: { titleKey: 'common.blacklakeFixed.module.trend', metrics: ['finished', 'cost'] },
  kpi: { titleKey: 'common.blacklakeFixed.module.kpi', metrics: ['finished', 'quality', 'stages'], missingKey: 'gap.kpi' },
  indicator: { titleKey: 'common.blacklakeFixed.module.indicator', metrics: ['finished', 'quality', 'stages'], missingKey: 'gap.indicator' },
  factory: { titleKey: 'common.blacklakeFixed.module.factory', metrics: ['finished', 'products', 'quality', 'stages', 'cost', 'materials'] },
  production: { titleKey: 'common.blacklakeFixed.module.production', metrics: ['finished', 'products', 'stages', 'quality'], missingKey: 'gap.production' },
  workshop: { titleKey: 'common.blacklakeFixed.module.workshop', metrics: ['stages'], missingKey: 'gap.workshop' },
  bom: { titleKey: 'common.blacklakeFixed.module.bom', metrics: ['materials'], missingKey: 'gap.bom' },
  process: { titleKey: 'common.blacklakeFixed.module.process', metrics: ['stages'], missingKey: 'gap.process' },
  labor: { titleKey: 'common.blacklakeFixed.module.labor', metrics: [], missingKey: 'gap.labor' },
  quality: { titleKey: 'common.blacklakeFixed.module.quality', metrics: ['quality'], missingKey: 'gap.quality' },
  alerts: { titleKey: 'common.blacklakeFixed.module.alerts', metrics: ['quality', 'cost'], missingKey: 'gap.alerts' },
  cost: { titleKey: 'common.blacklakeFixed.module.cost', metrics: ['cost', 'materials'] },
  costVariance: { titleKey: 'common.blacklakeFixed.module.costVariance', metrics: ['cost'], missingKey: 'gap.costVariance' },
  costExceptions: { titleKey: 'common.blacklakeFixed.module.costExceptions', metrics: ['cost', 'materials'], missingKey: 'gap.costExceptions' },
  supply: { titleKey: 'common.blacklakeFixed.module.supply', metrics: ['materials'], missingKey: 'gap.supply' },
  price: { titleKey: 'common.blacklakeFixed.module.price', metrics: ['issuePrice', 'materials'], missingKey: 'gap.price' },
} as const satisfies Record<string, Module>;

export type FixedBiModule = keyof typeof BLACKLAKE_MODULES;
export type Period = [string, string];
export type Snapshot = { production: ExternalProductionData | null; cost: ExternalCostData | null; period?: Period };

export type Point = ChartPoint;
export interface FixedChart {
  key: string;
  title: string;
  unit: string;
  kind: 'line' | 'bar';
  points: Point[];
  basis: string;
  total: number;
  previous: number | null;
  finding: string;
  /** Underlying rows of one point (B529 drill-down); absent when the chart has no row-level source. */
  drill?: (point: Point) => DrillTable;
  pointMetric?: Pick<FactoryAnalysisPointFocus, 'metric' | 'process' | 'unit'>;
}

/** Entry errors the cost endpoint flags (B531); none when the viewer cannot see cost. */
export function costAlerts(data: ExternalCostData | null): ExternalCostAlert[] {
  return data?.permissionMessage ? [] : data?.alerts ?? [];
}

/** 「黑湖录入异常：领料单价为负」 with the work order, issue line and value (B531). */
export function costAlertText(alert: ExternalCostAlert): string {
  return bi('alert.negativeUnitPrice', {
    order: alert.workOrderCode || bi('chart.unknownOrder'), line: alert.lineId, date: alert.issueDate,
    material: productLabel(alert.materialName, alert.materialCode),
    quantity: formatBiValue(alert.quantity, alert.unit ?? '').trim(),
    price: formatBiValue(alert.unitPrice, bi('chart.yuan')).trim(),
  });
}

export const formatBiValue = (value: number, unit: string) => `${localeNumber(value, { maximumFractionDigits: 2 })} ${unit}`;
const productLabel = (name: string | null, code: string) => {
  const label = name && name !== code ? `${name} · ${code}` : name || code || bi('chart.unknownProduct');
  return name?.includes('测试') ? `${label}${bi('chart.testOrderTag')}` : label;
};
const total = (points: Point[]) => points.reduce((sum, point) => sum + point.value, 0);

function grouped<Row>(rows: Row[], key: (row: Row) => string, value: (row: Row) => number): Point[] {
  const totals = new Map<string, number>();
  for (const row of rows) {
    const label = key(row);
    totals.set(label, (totals.get(label) ?? 0) + value(row));
  }
  return [...totals.entries()].map(([label, value]) => ({ label, value, key: label }));
}

const pointKey = (point: Point) => point.key ?? point.label;
const fmt = (value: number | null | undefined, unit = '') => value === null || value === undefined ? '—' : formatBiValue(value, unit).trim();
const col = (...keys: string[]) => keys.map(key => bi(`drill.col.${key}`));
function productionDrill(rows: ExternalProductionRow[], key: (row: ExternalProductionRow) => string): (point: Point) => DrillTable {
  return point => ({
    columns: col('date', 'product', 'process', 'good', 'defect'),
    rows: rows.filter(row => key(row) === pointKey(point)).map(row => [
      row.reportDate, productLabel(row.productName, row.productCode), row.processName,
      fmt(row.goodQty, row.unit), fmt(row.defectQty, row.unit),
    ]),
  });
}
function orderDrill(orders: ExternalWorkOrderCost[], key: (row: ExternalWorkOrderCost) => string): (point: Point) => DrillTable {
  return point => {
    const yuan = bi('chart.yuan');
    return {
      columns: col('date', 'workOrder', 'product', 'totalCost', 'materialCost', 'laborCost', 'note'),
      rows: orders.filter(row => key(row) === pointKey(point)).map(row => [
        row.costDate, row.workOrderCode, productLabel(row.productName, row.productCode),
        fmt(row.totalCost, yuan), fmt(row.materialCost, yuan), fmt(row.laborCost, yuan),
        row.costUnreliable ? bi('drill.unreliable', { value: fmt(row.rawTotalCost, yuan) }) : '',
      ]),
    };
  };
}
function issueDrill(issues: ExternalMaterialIssue[], key: (row: ExternalMaterialIssue) => string): (point: Point) => DrillTable {
  return point => {
    const yuan = bi('chart.yuan');
    return {
      columns: col('date', 'workOrder', 'material', 'quantity', 'unitPrice', 'issueCost'),
      rows: issues.filter(row => key(row) === pointKey(point)).map(row => [
        row.issueDate, row.workOrderCode || bi('chart.unknownOrder'), productLabel(row.materialName, row.materialCode),
        fmt(row.quantity, row.unit ?? ''), fmt(row.negativeUnitPrice ?? row.effectiveUnitPrice, yuan), fmt(row.issueCost, yuan),
      ]),
    };
  };
}

type ChartInput = Omit<FixedChart, 'finding' | 'total' | 'previous'>;
function chart(input: ChartInput, prior: Point[], totals?: { current: number; previous: number | null }): FixedChart[] {
  if (!input.points.length) return [];
  const points = [...input.points].sort(input.kind === 'line'
    ? (a, b) => a.label.localeCompare(b.label)
    : (a, b) => Number(a.label.includes(bi('chart.testOrderTag'))) - Number(b.label.includes(bi('chart.testOrderTag'))) || b.value - a.value || a.label.localeCompare(b.label, defaultLocale));
  const highest = points.reduce((high, point) => point.value > high.value ? point : high);
  const current = totals?.current ?? total(points);
  const previous = totals ? totals.previous : (prior.length ? total(prior) : null);
  const changeUnit = input.unit === '%' ? bi('chart.points') : input.unit;
  const comparison = previous === null ? bi('chart.noComparison')
    : bi('chart.comparison', { previous: formatBiValue(previous, input.unit), change: formatBiValue(current - previous, changeUnit) });
  return [{ ...input, points, total: current, previous,
    finding: bi('chart.finding', {
      title: input.title, current: formatBiValue(current, input.unit), peak: highest.label,
      highest: formatBiValue(highest.value, input.unit), comparison,
    }) }];
}

const finished = (rows: ExternalProductionRow[], unit: string) => rows.filter(row => row.processName === finishedStage && row.unit === unit);
function costPoints(data: ExternalCostData | null): Point[] {
  if (data?.permissionMessage) return [];
  // The cost page's plotted values are the daily total returned by this endpoint.
  return (data?.daily ?? []).flatMap(row => row.totalCost === null ? [] : [{ label: row.costDate, value: row.totalCost, key: row.costDate }]);
}

function productCosts(data: ExternalCostData | null): Point[] {
  if (data?.permissionMessage) return [];
  return (data?.products ?? []).flatMap(row => row.totalCost === null ? [] : [{
    label: productLabel(row.productName, row.productCode), value: row.totalCost, key: productLabel(row.productName, row.productCode),
  }]);
}

function rate(rows: ExternalProductionRow[]) {
  const { good, defect } = rows.reduce((acc, row) => ({
    good: acc.good + row.goodQty, defect: acc.defect + row.defectQty,
  }), { good: 0, defect: 0 });
  return good + defect > 0 ? defect * 100 / (good + defect) : null;
}

function dailyRates(rows: ExternalProductionRow[]): Point[] {
  const days = new Map<string, ExternalProductionRow[]>();
  for (const row of rows) {
    const day = days.get(row.reportDate) ?? [];
    day.push(row);
    days.set(row.reportDate, day);
  }
  return [...days].flatMap(([label, rows]) => {
    const value = rate(rows);
    return value === null ? [] : [{ label, value, key: label }];
  });
}

function weightedPrices(rows: ExternalMaterialIssue[]) {
  const days = new Map<string, { quantity: number; extendedPrice: number }>();
  let quantity = 0;
  let extendedPrice = 0;
  for (const row of rows) {
    if (row.effectiveUnitPrice === null || row.quantity <= 0
        || row.priceSource === 'price_missing' || row.priceSource === 'invalid_valuation') continue;
    const day = days.get(row.issueDate) ?? { quantity: 0, extendedPrice: 0 };
    day.quantity += row.quantity;
    day.extendedPrice += row.quantity * row.effectiveUnitPrice;
    days.set(row.issueDate, day);
    quantity += row.quantity;
    extendedPrice += row.quantity * row.effectiveUnitPrice;
  }
  return {
    average: quantity > 0 ? extendedPrice / quantity : null,
    points: [...days].map(([label, day]) => ({ label, value: day.extendedPrice / day.quantity, key: label })),
  };
}

function issuesByDate(snapshot: Snapshot) {
  const rows = snapshot.cost?.materialIssues ?? [];
  const period = snapshot.period;
  return period ? rows.filter(row => row.issueDate >= period[0] && row.issueDate <= period[1]) : rows;
}

export function fixedBiSnapshot(moduleKey: FixedBiModule, current: Snapshot, previous: Snapshot) {
  const module: Module = BLACKLAKE_MODULES[moduleKey];
  const rows = current.production?.rows ?? [];
  const prior = previous.production?.rows ?? [];
  const units = [...new Set(rows.map(row => row.unit).filter(Boolean))].sort();
  const notices = module.missingKey ? [bi(module.missingKey)] : [];
  const charts: FixedChart[] = [];

  for (const metric of module.metrics) {
    const start = charts.length;
    switch (metric) {
      case 'finished':
      case 'products': {
        const byDate = metric === 'finished';
        const key = byDate ? (row: ExternalProductionRow) => row.reportDate
          : (row: ExternalProductionRow) => row.productCode.startsWith('BCP') ? bi('chart.semiFinished')
            : row.productCode.startsWith('CP') ? productLabel(row.productName, row.productCode) : bi('chart.otherReceipts');
        const basis = bi('chart.finishedBasis');
        for (const unit of units) {
          charts.push(...chart({ key: `${metric}-${unit}`, title: bi(byDate ? 'chart.finished' : 'chart.products'),
            unit, basis, kind: byDate ? 'line' : 'bar', points: grouped(finished(rows, unit), key, row => row.goodQty),
            pointMetric: byDate ? { metric: 'good', process: finishedStage, unit } : undefined,
            drill: productionDrill(finished(rows, unit), key) },
          grouped(finished(prior, unit), key, row => row.goodQty)));
        }
        if (!byDate) {
          for (const unit of units) {
            const semi = finished(rows, unit).filter(row => row.productCode.startsWith('BCP')).reduce((sum, row) => sum + row.goodQty, 0);
            const productChart = charts.find(item => item.key === `products-${unit}`);
            if (semi && productChart) productChart.finding += bi('chart.semiFinding', { value: formatBiValue(semi, unit) });
            const codes = new Set(finished(rows, unit).filter(row => row.productName?.includes('测试')).map(row => row.productCode));
            const orders = current.cost?.workOrders.filter(row => codes.has(row.productCode) && row.productName?.includes('测试')) ?? [];
            if (productChart && orders.length && orders.every(row => row.totalCost !== null)) {
              const value = orders.reduce((sum, row) => sum + (row.totalCost ?? 0), 0);
              productChart.finding += bi('chart.testFinding', { count: orders.length, value: formatBiValue(value, bi('chart.yuan')) });
            }
          }
        }
        break;
      }
      case 'quality': {
        const keys = new Map(rows.map(row => [JSON.stringify([row.processName, row.unit]), row]));
        for (const [key, { processName, unit }] of keys) {
          if (!unit || !processName) continue;
          const same = (row: ExternalProductionRow) => row.processName === processName && row.unit === unit;
          const selected = rows.filter(same);
          const previousRows = prior.filter(same);
          const currentRate = rate(selected);
          if (currentRate === null) continue;
          const defects = selected.filter(row => row.defectQty > 0);
          const top = defects.reduce<ExternalProductionRow | null>((max, row) => !max || row.defectQty > max.defectQty ? row : max, null);
          const title = bi('chart.quality', { process: processName, unit });
          charts.push(...chart({ key: `quality-${key}`, title, unit: '%', kind: 'line', points: dailyRates(selected),
            pointMetric: { metric: 'defect_rate', process: processName, unit },
            basis: bi('chart.qualityBasis'), drill: productionDrill(selected, row => row.reportDate) },
          dailyRates(previousRows), { current: currentRate, previous: rate(previousRows) }));
          if (top) notices.push(bi('chart.qualityNotice', {
            date: top.reportDate, product: productLabel(top.productName, top.productCode),
            process: processName, value: formatBiValue(top.defectQty, unit),
          }));
        }
        break;
      }
      case 'stages':
        for (const unit of units) {
          const points = (data: ExternalProductionRow[]) => grouped(
            data.filter(row => row.unit === unit && row.processName), row => row.processName, row => row.goodQty);
          const before = new Map(points(prior).map(point => [point.label, point.value]));
          // Processes are independent; a batch can appear in multiple stages.
          for (const point of points(rows)) {
            const process = point.label;
            const trend = (data: ExternalProductionRow[]) => grouped(
              data.filter(row => row.unit === unit && row.processName === process), row => row.reportDate, row => row.goodQty);
            charts.push(...chart({ key: `stage-${JSON.stringify([process, unit])}`, title: bi('chart.stage', { process }), unit, kind: 'line',
              pointMetric: { metric: 'good', process, unit },
              points: trend(rows), basis: bi('chart.stageBasis'),
              drill: productionDrill(rows.filter(row => row.unit === unit && row.processName === process), row => row.reportDate) },
            trend(prior), { current: point.value, previous: before.get(process) ?? null }));
          }
        }
        break;
      case 'cost': {
        const cost = current.cost;
        const orders = cost?.permissionMessage ? [] : cost?.workOrders ?? [];
        charts.push(...chart({ key: 'cost-daily', title: bi('chart.costDaily'), unit: bi('chart.yuan'), kind: 'line',
          points: costPoints(cost), basis: bi('chart.costDailyBasis'), drill: orderDrill(orders, row => row.costDate) },
        costPoints(previous.cost)));
        if (moduleKey !== 'cost') {
          charts.push(...chart({ key: 'cost-product', title: bi('chart.costProduct'), unit: bi('chart.yuan'), kind: 'bar',
            points: productCosts(cost), basis: bi('chart.costProductBasis'),
            drill: orderDrill(orders, row => productLabel(row.productName, row.productCode)) }, productCosts(previous.cost)));
        }
        const testOrders = cost?.workOrders?.filter(row => row.productName?.includes('测试')) ?? [];
        const testCost = testOrders.reduce((sum, row) => sum + (row.totalCost ?? 0), 0);
        if (testOrders.length && testOrders.every(row => row.totalCost !== null)) {
          const productChart = charts.find(item => item.key === 'cost-product');
          if (productChart) productChart.finding += bi('chart.testFinding', { count: testOrders.length, value: formatBiValue(testCost, bi('chart.yuan')) });
        }
        const summary = cost?.summary;
        if (summary?.costMissingOrders) notices.push(bi('chart.missingCost', { count: summary.costMissingOrders }));
        if (summary?.overheadMissingCount) notices.push(bi('chart.missingOverhead', { count: summary.overheadMissingCount }));
        if (summary?.costUnreliableOrders) {
          const warning = bi('chart.unreliableCost', { count: summary.costUnreliableOrders });
          notices.push(warning);
          const dailyChart = charts.find(item => item.key === 'cost-daily');
          if (dailyChart) dailyChart.finding += `; ${warning}`;
        }
        for (const alert of costAlerts(cost)) notices.push(costAlertText(alert));
        for (const day of cost?.daily ?? []) {
          const count = cost?.workOrders?.filter(row => row.costDate === day.costDate && row.materialCost !== null && row.materialCost < 0).length ?? 0;
          if (!count && !day.hasMaterialCredit) continue;
          const warning = count ? bi('chart.creditCount', { date: day.costDate, count }) : bi('chart.materialCredit', { date: day.costDate });
          notices.push(warning);
          const dailyChart = charts.find(item => item.key === 'cost-daily');
          if (dailyChart) {
            dailyChart.finding += `; ${warning}`;
            const point = dailyChart.points.find(item => item.label === day.costDate);
            if (point) point.label += bi('chart.creditTag');
          }
        }
        break;
      }
      case 'materials': {
        const issues = current.cost?.materialIssues ?? [];
        const before = previous.cost?.materialIssues ?? [];
        const issueUnits = new Set(issues.map(row => row.unit));
        for (const unit of issueUnits) {
          if (!unit) continue;
          const points = (data: typeof issues) => grouped(data.filter(row => row.unit === unit),
            row => productLabel(row.materialName, row.materialCode), row => row.quantity);
          charts.push(...chart({ key: `issues-${unit}`, title: bi('chart.materials'), unit, kind: 'bar', points: points(issues),
            basis: bi('chart.materialsBasis'),
            drill: issueDrill(issues.filter(row => row.unit === unit), row => productLabel(row.materialName, row.materialCode)) },
          points(before)));
        }
        const missing = issues.filter(row => row.priceSource === 'price_missing' || row.priceSource === 'invalid_valuation');
        if (missing.length) {
          const sample = missing[0];
          notices.push(bi('chart.missingPrice', {
            count: missing.length, date: sample.issueDate, material: productLabel(sample.materialName, sample.materialCode),
            order: sample.workOrderCode || bi('chart.unknownOrder'),
          }));
        }
        break;
      }
      case 'issuePrice': {
        const rows = issuesByDate(current);
        const earlier = issuesByDate(previous);
        const key = (row: ExternalMaterialIssue) => JSON.stringify([row.materialCode, row.unit]);
        const eligible = rows.filter(row => row.unit && row.materialCode && row.effectiveUnitPrice !== null && row.quantity > 0
          && (row.priceSource === 'reported' || row.priceSource === 'moving_avg'));
        const byMaterial = new Map(eligible.map(row => [key(row), row]));
        // 按领料金额排前 3（演示要看金额最大的牛腩类原料，而不是领料条数最多的包材）。
        const ranked = grouped(eligible, key, row => row.issueCost ?? 0).sort((a, b) => b.value - a.value || a.label.localeCompare(b.label));
        if (ranked.length > 3) notices.push(bi('chart.priceLimit'));
        for (const { label } of ranked.slice(0, 3)) {
          const example = byMaterial.get(label);
          if (!example?.unit) continue;
          const currentPrice = weightedPrices(eligible.filter(row => key(row) === label));
          const previousPrice = weightedPrices(earlier.filter(row => key(row) === label));
          if (currentPrice.average === null) continue;
          charts.push(...chart({
            key: `issue-price-${label}`, title: bi('chart.price', { material: productLabel(example.materialName, example.materialCode) }),
            unit: bi('chart.yuanPerUnit', { unit: example.unit }), kind: 'line', points: currentPrice.points,
            basis: bi('chart.priceBasis'), drill: issueDrill(eligible.filter(row => key(row) === label), row => row.issueDate),
          }, previousPrice.points, { current: currentPrice.average, previous: previousPrice.average }));
        }
        break;
      }
    }
    if (charts.length === start) {
      notices.push(bi('chart.missingMetric', { metric: bi(`metric.${metric}`) }));
    }
  }
  if (module.metrics.some(metric => metric === 'cost' || metric === 'materials') && current.cost?.permissionMessage) {
    notices.push(current.cost.permissionMessage);
  }
  return { charts, notices };
}
