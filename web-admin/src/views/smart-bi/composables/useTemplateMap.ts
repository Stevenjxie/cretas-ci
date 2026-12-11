import { useT } from '@/i18n-pilot/useT';

/**
 * Week 6 — static mapping: which templates show on which page + their display labels.
 *
 * Why hardcoded instead of backend-driven:
 * - Page layout is a UI concern; backend shouldn't own UX decisions.
 * - Template codes evolve via PR; FE changes in lockstep.
 * - CI would catch a rename when all requested codes return as
 *   never_materialized_codes (100% miss rate).
 */

/** Pages → template_code[] (order matters, renders top-to-bottom left-to-right) */
export const PAGE_TEMPLATE_MAP: Record<string, readonly string[]> = {
  dashboard: [
    'monthly_trend',
    'top_n_by_dim',
    'category_distribution',
    'anomaly_detection',
  ],
  finance: [
    'profit_loss_statement',
    'revenue_management_report',
    'stored_value_card_consumption',
    'groupon_channel_breakdown',
  ],
  trend: [
    'monthly_trend',
    'period_comparison_trend',
    'weekday_weekend_pattern',
    'monthly_anomaly',
  ],
} as const;

export type TemplatePageKey = keyof typeof PAGE_TEMPLATE_MAP;

const { t } = useT();

export const TEMPLATE_TITLES: Readonly<Record<string, string>> = {
  monthly_trend: 'smartbi.template.title.monthly_trend',
  top_n_by_dim: 'smartbi.template.title.top_n_by_dim',
  category_distribution: 'smartbi.template.title.category_distribution',
  anomaly_detection: 'smartbi.template.title.anomaly_detection',
  pareto_analysis: 'smartbi.template.title.pareto_analysis',
  profit_loss_statement: 'smartbi.template.title.profit_loss_statement',
  revenue_management_report: 'smartbi.template.title.revenue_management_report',
  stored_value_card_consumption: 'smartbi.template.title.stored_value_card_consumption',
  groupon_channel_breakdown: 'smartbi.template.title.groupon_channel_breakdown',
  business_overview_summary: 'smartbi.template.title.business_overview_summary',
  payment_method_mix: 'smartbi.template.title.payment_method_mix',
  refund_analysis: 'smartbi.template.title.refund_analysis',
  reverse_checkout_stats: 'smartbi.template.title.reverse_checkout_stats',
  period_comparison_trend: 'smartbi.template.title.period_comparison_trend',
  weekday_weekend_pattern: 'smartbi.template.title.weekday_weekend_pattern',
  monthly_anomaly: 'smartbi.template.title.monthly_anomaly',
  channel_analysis: 'smartbi.template.title.channel_analysis',
  store_performance: 'smartbi.template.title.store_performance',
  staff_performance: 'smartbi.template.title.staff_performance',
  table_type_comparison: 'smartbi.template.title.table_type_comparison',
  store_customer_stratification: 'smartbi.template.title.store_customer_stratification',
  member_consumption: 'smartbi.template.title.member_consumption',
  member_deep_analytics: 'smartbi.template.title.member_deep_analytics',
  promotion_impact: 'smartbi.template.title.promotion_impact',
  reviews_sentiment_summary: 'smartbi.template.title.reviews_sentiment_summary',
  kitchen_dispatch_heatmap: 'smartbi.template.title.kitchen_dispatch_heatmap',
  purchase_inventory_inflow: 'smartbi.template.title.purchase_inventory_inflow',
  defect_rate_top_n: 'smartbi.template.title.defect_rate_top_n',
};

export const TEMPLATE_REQUIRED_FIELDS: Readonly<Record<string, string>> = {
  profit_loss_statement: 'smartbi.template.fields.profit_loss_statement',
  revenue_management_report: 'smartbi.template.fields.revenue_management_report',
  stored_value_card_consumption: 'smartbi.template.fields.stored_value_card_consumption',
  groupon_channel_breakdown: 'smartbi.template.fields.groupon_channel_breakdown',
  monthly_trend: 'smartbi.template.fields.monthly_trend',
  period_comparison_trend: 'smartbi.template.fields.period_comparison_trend',
  weekday_weekend_pattern: 'smartbi.template.fields.weekday_weekend_pattern',
  monthly_anomaly: 'smartbi.template.fields.monthly_anomaly',
  top_n_by_dim: 'smartbi.template.fields.top_n_by_dim',
  category_distribution: 'smartbi.template.fields.category_distribution',
  anomaly_detection: 'smartbi.template.fields.anomaly_detection',
};

export function getPageCodes(pageKey: string): readonly string[] {
  return PAGE_TEMPLATE_MAP[pageKey] || [];
}

/** 餐饮专属模板（储值卡/团购/门店营业额渠道/菜品等）：食品工厂、物流不展示。 */
export const RESTAURANT_ONLY_TEMPLATE_CODES: ReadonlySet<string> = new Set([
  'revenue_management_report',
  'stored_value_card_consumption',
  'groupon_channel_breakdown',
]);

/** 按业务域(auth store businessDomain: FACTORY/RESTAURANT/LOGISTICS)过滤模板。
 * 仅 FACTORY / LOGISTICS 隐藏餐饮专属；餐饮与未知(空)域保持原样。 */
export function getVisiblePageCodes(
  pageKey: string,
  businessDomain: string | undefined,
): readonly string[] {
  const codes = getPageCodes(pageKey);
  const domain = (businessDomain || '').toUpperCase();
  if (domain !== 'FACTORY' && domain !== 'LOGISTICS') return codes;
  return codes.filter((c) => !RESTAURANT_ONLY_TEMPLATE_CODES.has(c));
}

export function getTemplateTitle(code: string): string {
  const titleKey = TEMPLATE_TITLES[code];
  return titleKey ? t(titleKey) : code;
}

export function getRequiredFields(code: string): string {
  return t(TEMPLATE_REQUIRED_FIELDS[code] || 'smartbi.template.fields.default');
}
