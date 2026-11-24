import { useT } from '@/i18n-pilot/useT';
const { t: localize } = useT();

export interface WarehouseBatchPage<T> {
  content: T[];
  totalElements: number;
}

/** Read the complete inventory before publishing counts or location occupancy. */
export async function loadAllWarehouseBatches<T extends { id: string; factoryId: string }>(
  factoryId: string,
  fetchPage: (page: number) => Promise<WarehouseBatchPage<T>>,
  signal?: AbortSignal,
): Promise<T[]> {
  const rows: T[] = [];
  const seen = new Set<string>();
  let expectedTotal: number | undefined;
  for (let page = 1; page <= 1000; page++) {
    signal?.throwIfAborted();
    const result = await fetchPage(page);
    signal?.throwIfAborted();
    if (!Array.isArray(result?.content) || !Number.isInteger(result.totalElements) || result.totalElements < 0
      || (expectedTotal !== undefined && expectedTotal !== result.totalElements)) {
      throw new Error(localize('warehouse.warehouseinventorypages.text_54ffb70feb25'));
    }
    expectedTotal = result.totalElements;
    for (const row of result.content) {
      if (!row.id || seen.has(row.id) || row.factoryId !== factoryId) {
        throw new Error(localize('warehouse.warehouseinventorypages.text_1f37c22fe4f9'));
      }
      seen.add(row.id);
      rows.push(row);
    }
    if (rows.length === expectedTotal) return rows;
    if (result.content.length === 0 || rows.length > expectedTotal) {
      throw new Error(localize('warehouse.warehouseinventorypages.text_8f32ccadde70'));
    }
  }
  throw new Error(localize('warehouse.warehouseinventorypages.text_f1ac5109991b'));
}
