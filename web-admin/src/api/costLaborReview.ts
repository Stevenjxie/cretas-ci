import request, { get, post, put } from './request';

export const laborReviewStatuses = [
  'MATCHED', 'UNMATCHED_RULE', 'MISSING_HOURS', 'MISSING_UNIT',
  'INCOMPARABLE_UNIT', 'MISSING_QUANTITY', 'INVALID_QUANTITY', 'RULE_DISABLED', 'RULE_REVOKED',
] as const;

export type LaborReviewStatus = typeof laborReviewStatuses[number];
export const laborExternalStatuses = ['LINKED', 'UNLINKABLE', 'NO_EXTERNAL_DATA'] as const;
export type LaborReviewExternalStatus = typeof laborExternalStatuses[number];
export type LaborRuleBasis = 'PIECE' | 'TIME';
export type LaborRuleSource = 'COST_RULE' | 'PAYROLL_FALLBACK' | 'FACTORY_HOURLY_SETTINGS';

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
  basis: LaborRuleBasis;
  goodQuantity: number | null;
  outputUnit: string | null;
  workMinutes: number | null;
  personHours: number | null;
  ruleStatus: LaborReviewStatus;
  externalStatus: LaborReviewExternalStatus;
  ruleAmount: number | null;
  externalAmount: number | null;
  difference: number | null;
  ruleSource?: LaborRuleSource;
  costRuleId?: string | null;
  costRuleVersion?: number | null;
  revocationReason?: LaborRuleRevocationReason | null;
  revocationDetail?: string | null;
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

export const revocationReasons = [
  'INCORRECT_RATE', 'PROCESS_CHANGED', 'PRODUCT_DISCONTINUED', 'NO_LONGER_APPLIES', 'OTHER',
] as const;
export type LaborRuleRevocationReason = typeof revocationReasons[number];

export interface LaborRuleEdit {
  expectedVersion: number | null;
  name: string;
  processId: string | null;
  processStageType: string | null;
  productTypeId: string | null;
  basis: LaborRuleBasis;
  rate: number | null;
  unit: string;
  priority: number;
  effectiveFrom: string;
  effectiveTo: string | null;
}

export interface LaborRuleVersion extends Omit<LaborRuleEdit, 'expectedVersion' | 'priority' | 'effectiveFrom'> {
  ruleId: string;
  version: number;
  priority: number | null;
  effectiveFrom: string | null;
  tier1Threshold: number | null;
  tier2Threshold: number | null;
  tier2Rate: number | null;
  tier3Rate: number | null;
  status: 'ACTIVE' | 'DISABLED' | 'REVOKED';
  source: 'COPIED_FROM_PAYROLL' | 'MANUAL';
  sourcePayrollRuleId: number | null;
  revocationReason: LaborRuleRevocationReason | null;
  revocationDetail: string | null;
  createdBy: number;
  createdAt: string;
}

interface LaborRuleList {
  amountsMasked: boolean;
  businessDate: string;
  versions: LaborRuleVersion[];
}

interface LaborRuleCopyReceipt {
  factoryId: string;
  keyFields: string[];
  copied: number;
  skipped: number;
}

export function getLaborRules(factoryId: string, signal: AbortSignal) {
  return get<LaborRuleList>(`${endpoint(factoryId)}/rules`, { signal, _silent: true });
}

export function saveLaborRule(factoryId: string, ruleId: string | null, data: LaborRuleEdit) {
  const path = `${endpoint(factoryId)}/rules`;
  return ruleId
    ? put<LaborRuleVersion>(`${path}/${encodeURIComponent(ruleId)}`, data, { _silent: true })
    : post<LaborRuleVersion>(path, data, { _silent: true });
}

export function revokeLaborRule(factoryId: string, ruleId: string,
  data: { expectedVersion: number; reason: LaborRuleRevocationReason; detail: string | null }) {
  return post<LaborRuleVersion>(`${endpoint(factoryId)}/rules/${encodeURIComponent(ruleId)}/revoke`,
    data, { _silent: true });
}

export function copyLaborRules(factoryId: string) {
  return post<LaborRuleCopyReceipt>(`${endpoint(factoryId)}/rules/copy-from-payroll`, undefined, { _silent: true });
}
