import request, { get } from './request';

export const laborReviewStatuses = [
  'MATCHED', 'UNMATCHED_RULE', 'MISSING_HOURS', 'MISSING_UNIT',
  'INCOMPARABLE_UNIT', 'MISSING_QUANTITY', 'INVALID_QUANTITY', 'RULE_DISABLED',
] as const;

export type LaborReviewStatus = typeof laborReviewStatuses[number];
export type LaborReviewExternalStatus = 'NO_EXTERNAL_DATA';

export interface LaborReviewFilter {
  startDate: string;
  endDate: string;
  process: string;
  productId: string;
  order: string;
}

export interface LaborReviewRow {
  reportId: number;
  reportDate: string;
  processId: string | null;
  processName: string | null;
  productId: string | null;
  productName: string | null;
  orderId: string | null;
  orderNumber: string | null;
  reporterId: number | null;
  reporterName: string | null;
  basis: 'PIECE' | 'TIME';
  goodQuantity: number | null;
  outputUnit: string | null;
  workMinutes: number | null;
  personHours: number | null;
  ruleStatus: LaborReviewStatus;
  externalStatus: LaborReviewExternalStatus;
  ruleAmount: number | null;
  externalAmount: number | null;
  difference: number | null;
}

export interface LaborReviewResult {
  filter: LaborReviewFilter;
  dataAsOf: string;
  currency: string;
  amountsMasked: boolean;
  protectedReportsExcluded: boolean;
  statusCounts: Record<LaborReviewStatus, number>;
  externalStatusCounts: Record<LaborReviewExternalStatus, number>;
  ruleTotal: number | null;
  externalTotal: number | null;
  differenceTotal: number | null;
  rows: LaborReviewRow[];
}

function endpoint(factoryId: string) {
  return `/${encodeURIComponent(factoryId)}/production/cost-labor-review`;
}

export function getLaborReview(factoryId: string, params: LaborReviewFilter, signal: AbortSignal) {
  return get<LaborReviewResult>(endpoint(factoryId), { params, signal });
}

export function exportLaborReview(factoryId: string, params: LaborReviewFilter, signal: AbortSignal) {
  return request.get<Blob>(`${endpoint(factoryId)}/export`, {
    params, signal, responseType: 'blob', _keepResponse: true,
  });
}
