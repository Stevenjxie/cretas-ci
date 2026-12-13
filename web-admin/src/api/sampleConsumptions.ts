import { get, post, put } from '@/api/request';
import type { PageResponse } from '@/types/api';

export const SAMPLE_TYPES = ['INSPECTION', 'QUALITY_CHECK', 'METAL_DETECTION', 'WEIGHT_CHECK',
  'QUALITY_INSPECTION', 'FIRST_ARTICLE', 'FOOD_SAMPLE'] as const;
export type SampleType = (typeof SAMPLE_TYPES)[number];
export type SampleStockType = 'MATERIAL_BATCH' | 'SEMI_FINISHED' | 'FINISHED_GOODS';
export type SampleStatus = 'REGISTERED' | 'DEDUCTED' | 'REVERSED' | 'CANCELLED';
export type SampleDisposition = 'DESTROYED' | 'RETAINED_OUT' | 'SENT_OUT';
export type SamplePortionKind = 'RELEASED' | 'PENDING_LOT' | 'PENDING_UNLOTTED';

export interface SampleConsumption {
  id: number;
  sampleType: SampleType;
  sourceRecordId: string;
  stockType: SampleStockType;
  stockId: string;
  stockBatchNumber: string;
  itemName: string | null;
  quantity: number;
  unit: string;
  stockQuantity: number;
  stockUnit: string;
  status: SampleStatus;
  disposition: SampleDisposition | null;
  registeredAt: string;
  closeReason: string | null;
  stockActionHint?: string | null;
}

export interface SamplePortion {
  stockPortion: SamplePortionKind;
  holdLotId: number | null;
  available: number;
}

export interface SampleCandidate {
  stockType: SampleStockType;
  stockId: string;
  batchNumber: string;
  itemName: string | null;
  form: 'RAW' | 'WIP' | 'SEMI' | 'FINISHED';
  available: number;
  unit: string;
  portions: SamplePortion[];
}

export interface SampleCandidates {
  consuming: boolean;
  batchNumber: string | null;
  productName: string | null;
  candidates: SampleCandidate[];
  existing: SampleConsumption[];
}

export interface RegisterSample {
  requestId: string;
  sampleType: SampleType;
  sourceRecordId: string;
  stockType: SampleStockType;
  stockId: string;
  stockPortion?: SamplePortionKind;
  holdLotId?: number;
  quantity: number;
  unit: string;
  disposition?: SampleDisposition;
}

const base = (factoryId: string) => `/${factoryId}/quality/sample-consumptions`;
const settings = (factoryId: string) => `/${factoryId}/settings/production`;

export const getSamplePolicy = (factoryId: string) =>
  get<{ consumingTypes: SampleType[] }>(`${base(factoryId)}/policy`, { _silent: true });

export const getSampleConsumptions = (factoryId: string,
  params: { sampleType?: SampleType; status?: SampleStatus; batchNumber?: string; page: number; size: number }) =>
  get<PageResponse<SampleConsumption>>(base(factoryId), { params, _silent: true });

export const getSampleCandidates = (factoryId: string, sampleType: SampleType, sourceRecordId: string) =>
  get<SampleCandidates>(`${base(factoryId)}/candidates`, { params: { sampleType, sourceRecordId }, _silent: true });

export const registerSample = (factoryId: string, body: RegisterSample) =>
  post<SampleConsumption>(base(factoryId), body);

export const confirmSample = (factoryId: string, id: number, disposition: SampleDisposition) =>
  post<SampleConsumption>(`${base(factoryId)}/${id}/confirm`, { disposition });

export const closeSample = (factoryId: string, id: number, action: 'reverse' | 'cancel', reason: string) =>
  post<SampleConsumption>(`${base(factoryId)}/${id}/${action}`, { reason });

/** Production settings support partial updates. Refresh the snapshot before merging this field. */
export async function saveSamplePolicy(factoryId: string, consuming: readonly SampleType[]) {
  const current = await get<Record<string, unknown>>(settings(factoryId), { _silent: true });
  if (!current.success || !current.data) return current;
  return put<Record<string, unknown>>(settings(factoryId), {
    ...current.data,
    qcSampleConsumptionByType: Object.fromEntries(SAMPLE_TYPES.map(type => [type, consuming.includes(type)])),
  });
}
