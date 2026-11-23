import { get } from '@/api/request';
import type { PageResponse } from '@/types/api';

export type ProcessCheckType = 'INSPECTION' | 'QUALITY_CHECK' | 'METAL_DETECTION' | 'WEIGHT_CHECK';

export interface ProcessCheckRow {
  id: number;
  checkedAt: string;
  batchNumber: string;
  productTypeId: string;
  productName: string | null;
  stageName: string | null;
  type: ProcessCheckType;
  typeName: string;
  operatorName: string | null;
  inputWeight: number | null;
  outputWeight: number | null;
  passCount: number | null;
  failCount: number | null;
  productTemperature: number | null;
  notes: string | null;
}

export interface ProcessCheckResult {
  records: PageResponse<ProcessCheckRow>;
  typeCounts: { type: ProcessCheckType; typeName: string; count: number }[];
}

export interface ProcessCheckFilters {
  dateFrom?: string;
  dateTo?: string;
  type?: ProcessCheckType;
  productTypeId?: string;
  batchNumber?: string;
}

export function getProcessChecks(factoryId: string, params: ProcessCheckFilters & { page: number; size: number }) {
  return get<ProcessCheckResult>(`/${factoryId}/quality/process-checks`, { params, _silent: true });
}

export function getProcessCheckProductOptions(factoryId: string) {
  return get<PageResponse<{ id: string; name: string }>>(`/${factoryId}/product-types/options`, { _silent: true });
}
