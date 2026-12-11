import { adminGet } from './request';
import type { ApiResponse } from '@/types/api';

/**
 * 平台工作区「客户驾驶舱」只读页的数据来源。
 *
 * 只有这一条 GET：`/api/mobile/{factoryId}/smart-bi/dashboard`，用平台自己的登录令牌 + 所选工厂编号。
 * 后端按平台身份放行图表金额（采购金额不放行），本页不调用任何写接口，也不进入工厂只读查看模式。
 */
export type CustomerDashboardPeriod = 'month' | 'quarter' | 'year';

export interface CustomerDashboardChart {
  chartType?: string | null;
  title?: string | null;
  xAxisField?: string | null;
  yAxisField?: string | null;
  seriesField?: string | null;
  data?: Array<Record<string, unknown>> | null;
}

export interface CustomerDashboardKpi {
  key?: string | null;
  title?: string | null;
  value?: string | null;
  rawValue?: number | null;
  unit?: string | null;
}

export interface CustomerDashboardRanking {
  rank?: number | null;
  name?: string | null;
  value?: number | null;
}

export interface CustomerDashboardSection {
  kpiCards?: CustomerDashboardKpi[] | null;
  charts?: Record<string, CustomerDashboardChart | null> | null;
  rankings?: Record<string, CustomerDashboardRanking[] | null> | null;
  amountsHidden?: boolean | null;
}

export interface CustomerDashboardPayload {
  period?: string | null;
  startDate?: string | null;
  endDate?: string | null;
  sales?: CustomerDashboardSection | null;
  finance?: CustomerDashboardSection | null;
  inventory?: CustomerDashboardSection | null;
  production?: CustomerDashboardSection | null;
  quality?: CustomerDashboardSection | null;
  departmentRanking?: CustomerDashboardRanking[] | null;
  regionRanking?: CustomerDashboardRanking[] | null;
}

export function getCustomerDashboard(
  factoryId: string,
  period: CustomerDashboardPeriod,
): Promise<ApiResponse<CustomerDashboardPayload>> {
  return adminGet<CustomerDashboardPayload>(
    `/api/mobile/${encodeURIComponent(factoryId)}/smart-bi/dashboard`,
    { params: { period } },
  );
}
