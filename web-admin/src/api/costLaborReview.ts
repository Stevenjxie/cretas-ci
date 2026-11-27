import request, { get, post } from './request';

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

export interface LaborImportPreviewRow {
  line: number;
  planId: string | null;
  planNumber: string | null;
  before: number | null;
  after: number | null;
  error: string | null;
  hint: string | null;
}

export interface LaborImportPreview {
  rows: LaborImportPreviewRow[];
  changeCount: number;
  total: number;
  token: string | null;
  expiresAt: string | null;
}

export interface LaborImportConfirmation {
  rows: { line: number; planId: string; actualLaborCost: number }[];
  replayed: boolean;
}

export function downloadLaborImportTemplate(factoryId: string, params: LaborReviewFilter, signal: AbortSignal) {
  return request.get<Blob>(`${endpoint(factoryId)}/import/template`, {
    params, signal, responseType: 'blob', _keepResponse: true,
  });
}

export function previewLaborImport(factoryId: string, file: File, signal: AbortSignal) {
  const form = new FormData();
  form.append('file', file);
  return post<LaborImportPreview>(`${endpoint(factoryId)}/import/preview`, form, { signal, _silent: true });
}

export function confirmLaborImport(factoryId: string, token: string, signal: AbortSignal) {
  return post<LaborImportConfirmation>(`${endpoint(factoryId)}/import/confirm`, { token }, { signal, _silent: true });
}
