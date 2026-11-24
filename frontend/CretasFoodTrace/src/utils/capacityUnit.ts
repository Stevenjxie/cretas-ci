export type CapacityUnitCode = 'PIECE' | 'KG' | 'BATCH';

/** Read the server's preview code as sent. Product labels are for display. */
export function getPreviewCapacityUnit(unit: unknown): CapacityUnitCode | null {
  return unit === 'PIECE' || unit === 'KG' || unit === 'BATCH' ? unit : null;
}
