/**
 * 经营分析页顶部四张概览卡 (工厂): 把业务系统里的真实读数写成几句事实。
 *
 * 原来这四张卡读餐饮 POS 汇总 (账单/门店), 工厂账号下全空, 趋势卡还写着「工作日日均营收 ¥0」。
 * 现在每张卡读工厂自己的数据: 销售订单 / 往来余额 / 近一年生产 / KPI。
 *
 * 规则: 没有读数就不写那一句 (⛔ 不把 null 写成 0); 一句都写不出时 empty 给出原因, 卡片显示它。
 * 同一组句子也是右侧 AI 面板的上下文 (summary / dataScope / unavailableMetrics)。
 */

import { i18n } from '@/i18n';
import { localizedUnit } from '@/utils/localizedUnit';

const tx = (key: string, params?: Record<string, unknown>): string => i18n.global.t(key, params ?? {});
const isZh = (): boolean => String(i18n.global.locale.value).startsWith('zh');
const numLocale = (): string => String(i18n.global.locale.value);

export interface OverviewBlock {
  bullets: string[];
  /** 没有任何读数时给用户看的原因; 有读数时为 null */
  empty: string | null;
  /** 给 AI 面板的数据摘要 */
  summary: string;
  /** 给 AI 面板: 这些数字来自哪里、截至何时 */
  dataScope: string;
  /** 给 AI 面板: 这张卡没有、不能据此推断的指标 */
  unavailableMetrics: string[];
}

type Num = number | null | undefined;

const has = (v: Num): v is number => typeof v === 'number' && Number.isFinite(v);

/** 金额: 1 万以上用「万元」, 以下用「元」, 两位小数; 没有读数显示「—」。 */
export function fmtWan(v: Num): string {
  if (!has(v)) return '—';
  if (!isZh()) {
    // en / it 没有「万」: 写完整金额, 币种写法与图表解读一致 (en: CN¥1,234.00; it: 1.234,00 CN¥)。
    const n = v.toLocaleString(numLocale(), { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    return numLocale().startsWith('en') ? `CN¥${n}` : `${n} CN¥`;
  }
  if (Math.abs(v) >= 1e4) return `${(v / 1e4).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}万元`;
  return `${v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}元`;
}

const fmtQty = (v: number): string => v.toLocaleString(isZh() ? 'zh-CN' : numLocale(), { maximumFractionDigits: 2 });
/** 数量单位 (卷 / 箱 / kg ...) 是界面文字: en / it 走已有的单位翻译表, 中文原样。 */
const unitText = (unit: string | null | undefined): string => (unit == null ? '' : isZh() ? unit : localizedUnit(unit));

function block(bullets: string[], empty: string, dataScope: string, unavailableMetrics: string[]): OverviewBlock {
  return {
    bullets,
    empty: bullets.length ? null : empty,
    summary: bullets.length ? bullets.join('；') : empty,
    dataScope,
    unavailableMetrics,
  };
}

// ---------------------------------------------------------------- 销售订单

export interface FactorySalesSummaryLike {
  orderCount: number;
  effectiveOrderCount: number;
  cancelledCount: number;
  draftCount: number;
  rejectedCount: number;
  inFlightCount: number;
  orderAmount: number | null;
  ordersWithoutAmount: number;
  firstOrderDate: string | null;
  lastOrderDate: string | null;
  topCustomers: { name: string; orders: number; amount: number | null }[];
  topProducts: { name: string; unit: string | null; quantity: number | null; amount: number | null }[];
  /** 后端按价格权限去掉了金额 */
  amountsHidden?: boolean;
}

export function factorySalesOverview(s: FactorySalesSummaryLike | null | undefined): OverviewBlock {
  const scope = tx('common.bizOverview.salesScope');
  const unavailable = [tx('common.bizOverview.unavCollection'), tx('common.bizOverview.unavGrossProfit'), tx('common.bizOverview.unavReturns')];
  if (!s || s.orderCount <= 0) return block([], tx('common.bizOverview.salesEmpty'), scope, unavailable);

  const bullets: string[] = [];
  const span = s.firstOrderDate && s.lastOrderDate ? tx('common.bizOverview.span', { from: s.firstOrderDate, to: s.lastOrderDate }) : '';
  if (s.effectiveOrderCount > 0) {
    if (s.amountsHidden) bullets.push(tx('common.bizOverview.salesEffective', { count: s.effectiveOrderCount, span }), i18n.global.t('common.dashboard.amountsHidden'));
    else bullets.push(has(s.orderAmount)
      ? tx('common.bizOverview.salesEffectiveAmount', { count: s.effectiveOrderCount, amount: fmtWan(s.orderAmount), span })
      : tx('common.bizOverview.salesEffectiveNoAmount', { count: s.effectiveOrderCount, span }));
    if (has(s.orderAmount) && s.ordersWithoutAmount > 0) bullets.push(tx('common.bizOverview.salesWithoutAmount', { count: s.ordersWithoutAmount }));
  }
  if (s.inFlightCount > 0) bullets.push(tx('common.bizOverview.salesInFlight', { count: s.inFlightCount }));

  const customer = s.topCustomers.find(c => has(c.amount));
  if (customer) bullets.push(tx('common.bizOverview.salesTopCustomer', { name: customer.name, amount: fmtWan(customer.amount), orders: customer.orders }));
  const product = s.topProducts.find(p => has(p.amount));
  if (product) {
    const qty = has(product.quantity) ? tx('common.bizOverview.qtyPrefix', { qty: `${fmtQty(product.quantity)} ${unitText(product.unit)}`.trim() }) : '';
    bullets.push(tx('common.bizOverview.salesTopProduct', { name: product.name, qty, amount: fmtWan(product.amount) }));
  }

  const excluded = [
    s.cancelledCount > 0 ? tx('common.bizOverview.cancelled', { count: s.cancelledCount }) : '',
    s.draftCount > 0 ? tx('common.bizOverview.draft', { count: s.draftCount }) : '',
    s.rejectedCount > 0 ? tx('common.bizOverview.rejected', { count: s.rejectedCount }) : '',
  ].filter(Boolean);
  if (excluded.length) bullets.push(tx('common.bizOverview.salesExcluded', { items: excluded.join(tx('common.analyticsHome.listSeparator')) }));

  return block(bullets, tx('common.bizOverview.salesEmptyEffective'), scope, unavailable);
}

// ---------------------------------------------------------------- 往来余额

export interface FactoryFinanceLike {
  accountsReceivable?: Num;
  accountsPayable?: Num;
  customerPrepayments?: Num;
  /** Localized denial from the report API. */
  arApAmountNotice?: string;
  /** 挂账单据条数 / 有无挂账单据 (后端与「财务管理 → 应收应付」同一份实现) */
  arApLedgerEntryCount?: Num;
  hasArApLedgerEntries?: boolean | null;
  arApNote?: string | null;
  // 下面几项不用: 收入取自空的发货表 (查不到时后端填 0), 成本/利润在这里也常为空;
  // 损益以「财务」看板上传的报表为准
  totalRevenue?: Num;
  totalCost?: Num;
  totalProfit?: Num;
}

/** 中文原文 (测试与对账用); 界面上走 noArapLedgerText() 跟随语言。 */
export const NO_ARAP_LEDGER_TEXT = '本厂尚未生成挂账单据（应收按已发货/已确认未收款挂账，应付按已入库/已确认未付款挂账），应收、应付暂无余额可统计';

const noArapLedgerText = (): string => tx('common.bizOverview.noArapLedger');

export function factoryFinanceOverview(f: FactoryFinanceLike | null | undefined): OverviewBlock {
  const bullets: string[] = [];
  const scope = tx('common.bizOverview.financeScope');
  const unavailable = [tx('common.bizOverview.unavRevenue'), tx('common.bizOverview.unavOpCost'), tx('common.bizOverview.unavGrossProfit'), tx('common.bizOverview.unavGrossMargin'), tx('common.bizOverview.unavNetProfit')];
  if (f?.arApAmountNotice) return block(bullets, f.arApAmountNotice, '', unavailable);
  const noLedger = f?.hasArApLedgerEntries === false;
  if (f && !noLedger) {
    if (has(f.accountsReceivable)) bullets.push(tx('common.bizOverview.receivable', { amount: fmtWan(f.accountsReceivable) }));
    if (has(f.accountsPayable)) bullets.push(tx('common.bizOverview.payable', { amount: fmtWan(f.accountsPayable) }));
    if (has(f.customerPrepayments) && (f.customerPrepayments as number) > 0) {
      bullets.push(tx('common.bizOverview.prepayment', { amount: fmtWan(f.customerPrepayments) }));
    }
  }
  return block(
    bullets,
    noLedger ? noArapLedgerText() : tx('common.bizOverview.financeEmpty'),
    scope,
    unavailable,
  );
}

// ---------------------------------------------------------------- 近一年生产

export interface FactoryTrendLike {
  productionTrend?: { date: string; value?: Num }[] | null;
  costTrend?: { date: string; value?: Num }[] | null;
}

export interface ProductionByProductLike {
  productName: string;
  totalQuantity?: Num;
  unit?: string | null;
}

export function factoryTrendOverview(
  t: FactoryTrendLike | null | undefined,
  products: ProductionByProductLike[] | null | undefined,
): OverviewBlock {
  const bullets: string[] = [];
  const producing = (t?.productionTrend ?? []).filter(p => has(p.value) && (p.value as number) > 0);
  if (producing.length) {
    const last = producing.map(p => p.date).sort().at(-1);
    bullets.push(tx('common.bizOverview.producingDays', { days: producing.length, last }));
  }
  const costDays = (t?.costTrend ?? []).filter(c => has(c.value) && (c.value as number) > 0);
  if (costDays.length) {
    const total = costDays.reduce((sum, c) => sum + (c.value as number), 0);
    bullets.push(tx('common.bizOverview.costTotal', { amount: fmtWan(total), days: costDays.length }));
  }
  const top = (products ?? []).filter(p => has(p.totalQuantity) && (p.totalQuantity as number) > 0)
    .sort((a, b) => (b.totalQuantity as number) - (a.totalQuantity as number))[0];
  if (top) bullets.push(tx('common.bizOverview.topProduct', { name: top.productName, qty: `${fmtQty(top.totalQuantity as number)} ${unitText(top.unit)}`.trim() }));

  return block(
    bullets,
    tx('common.bizOverview.trendEmpty'),
    tx('common.bizOverview.trendScope'),
    [tx('common.bizOverview.unavOutputTotal'), tx('common.bizOverview.unavYieldTrend')],
  );
}

// ---------------------------------------------------------------- KPI

export interface FactoryKpiLike {
  amountsHidden?: boolean;
  unitCost?: Num;
  bomVarianceRate?: Num;
  avgCycleTime?: Num;
  outputCompletionRate?: Num;
  [k: string]: unknown;
}

/**
 * 平均生产周期: 后端 avgCycleTime 的单位是【分钟】(已完成批次 end_time-start_time 均值,
 * ProductionBatchRepository.calculateAvgCycleTimeMinutes); 原来这里写「小时」、KPI 看板写「min」, 同一个数两个单位。
 * 统一在这里换算: 不到 90 分钟写分钟, 否则写小时 (672.54 分钟 ≈ 11.2 小时)。
 */
export function fmtCycleMinutes(minutes: number): string {
  if (minutes < 90) return tx('common.bizOverview.minutes', { value: Math.round(minutes) });
  return tx('common.bizOverview.hours', { value: (minutes / 60).toFixed(1) });
}

/** 概览只放读数可靠的四项; OEE、一次合格率、准时交付等在下方「KPI·指标」看板看 */
export function factoryKpiOverview(k: FactoryKpiLike | null | undefined): OverviewBlock {
  const bullets: string[] = [];
  const hidden = k?.amountsHidden === true;
  const hasUnitCost = !hidden && !!k && has(k.unitCost);
  if (hidden) bullets.push(`${tx('common.blacklakeCost.detail.unitCost')} ${tx('common.dashboard.procurement.amountsHidden')}`);
  if (hasUnitCost) bullets.push(tx('common.bizOverview.unitCost', { value: (k!.unitCost as number).toFixed(2) }));
  if (!hidden && k && has(k.bomVarianceRate)) {
    bullets.push(tx('common.bizOverview.bomVariance', { value: k.bomVarianceRate.toFixed(2), over: k.bomVarianceRate > 5 ? tx('common.bizOverview.bomOver') : '' }));
  }
  if (k && has(k.avgCycleTime)) bullets.push(tx('common.bizOverview.cycle', { value: fmtCycleMinutes(k.avgCycleTime) }));
  if (k && has(k.outputCompletionRate)) bullets.push(tx('common.bizOverview.completion', { value: k.outputCompletionRate.toFixed(1) }));
  // 没有成本数据时如实说没有 (后端无成本返 null), 不显示「0.00 元」
  if (bullets.length && !hidden && !hasUnitCost) bullets.unshift(tx('common.bizOverview.unitCostNone'));
  return block(
    bullets,
    tx('common.bizOverview.kpiEmpty'),
    tx('common.bizOverview.kpiScope'),
    [tx('common.bizOverview.unavOee'), tx('common.bizOverview.unavFirstPass'), tx('common.bizOverview.unavOnTime')],
  );
}
