/** Both cost views share navigation and module access. */
export const COST_SUMMARY_PATH = '/production-analytics/cost-summary';
export const COST_PRODUCT_PATH = '/production-analytics/cost-by-product';
export const COST_PAGE_PATHS = [COST_SUMMARY_PATH, COST_PRODUCT_PATH] as const;
