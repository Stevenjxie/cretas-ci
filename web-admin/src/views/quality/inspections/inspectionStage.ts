export const inspectionStages = ['INCOMING', 'IN_PROCESS', 'WAREHOUSE_IN', 'OUTBOUND', 'OTHER'] as const;
export const inspectionObjectTypes = ['MATERIAL_BATCH', 'PRODUCTION_BATCH', 'FINISHED_GOODS_BATCH', 'SALES_DELIVERY'] as const;

export type InspectionStage = typeof inspectionStages[number];
export type InspectionStageFilter = InspectionStage | 'ALL' | 'UNASSIGNED';
export type InspectionObjectType = typeof inspectionObjectTypes[number];

export interface InspectionObject {
  type: InspectionObjectType;
  id: string;
  number: string;
}

export interface InspectionStandardOption {
  id: string;
  itemCode: string;
  itemName: string;
  version: number;
}

export interface InspectionStandardSnapshot {
  basis?: string;
  label?: string;
  itemVersion?: number;
  items?: Array<{ label: string; itemVersion: number }>;
}

export const objectsByStage: Record<InspectionStage, readonly InspectionObjectType[]> = {
  INCOMING: ['MATERIAL_BATCH'],
  IN_PROCESS: ['PRODUCTION_BATCH'],
  WAREHOUSE_IN: ['FINISHED_GOODS_BATCH'],
  OUTBOUND: ['SALES_DELIVERY'],
  OTHER: ['MATERIAL_BATCH', 'FINISHED_GOODS_BATCH', 'SALES_DELIVERY'],
};

export function readStandardVersions(snapshot?: InspectionStandardSnapshot | null): string[] {
  if (!snapshot) return [];
  const itemVersion = snapshot.itemVersion;
  if (itemVersion != null && snapshot.label) return [`${snapshot.label} · v${itemVersion}`];
  return snapshot.items?.filter(item => item.itemVersion != null)
    .map(item => `${item.label} · v${item.itemVersion}`) ?? [];
}
