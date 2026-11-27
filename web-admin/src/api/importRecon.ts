import { get } from './request';

export type ReconStatus = 'NOT_CONFIGURED' | 'NOT_MEASURED' | 'PENDING' | 'MEASURED' | 'PARTIAL' | 'FAILED';
type ReconSource = 'OUTPUT_BY_DAY' | 'OUTPUT_BY_LOT';
type ReconReason = 'NO_MATCHING_SOURCE' | 'MISSING_SOURCE' | 'INCOMPLETE_SOURCE' | 'DUPLICATE_SOURCE'
  | 'UNIT_UNAVAILABLE' | 'INPUT_LIMIT' | 'UNVERIFIED_UPLOAD';

interface Side {
  file: string;
  sheets: string[];
  lots: string[];
  quantity: number | null;
}

export interface ImportReconSummary {
  status: ReconStatus;
  run: {
    checkedDays: number;
    differences: number;
    omitted: number;
    unchecked: { date: string | null; source: ReconSource | null; reason: ReconReason }[];
  } | null;
  openCount: number;
  differences: { date: string; code: string; unit: 'BOX' | 'KG'; day: Side; lot: Side; difference: number }[];
}

export const readImportReconSummary = (factoryId: string) =>
  get<ImportReconSummary>(`/${encodeURIComponent(factoryId)}/import-recon/summary`, { _silent: true });
