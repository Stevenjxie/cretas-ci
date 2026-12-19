import { get } from '@/api/request';
import { getSalesOrderDocumentTrace } from '@/api/documentTrace';

interface PhysicalReturn {
  id: string;
  factoryId: string;
  sourceOrderId: string;
  returnType: string;
  status: string;
  withGoods?: boolean;
  items: { productTypeId: string; quantity: number }[];
}

// Persisted physical returns use inventory units. Match ReturnOrderServiceImpl:
// drafts reserve stock too, but rejected returns and refunds without goods do not.
export async function physicalReturnsByProduct(factoryId: string, orderId: string) {
  const trace = await getSalesOrderDocumentTrace(factoryId, orderId);
  const anchor = trace.data;
  if (!trace.success || anchor?.anchorType !== 'SALES_ORDER' || anchor.anchorId !== orderId
    || !Array.isArray(anchor.documents)) throw new Error('Invalid sales order trace');

  const ids = new Set(anchor.documents.filter(d => d.documentType === 'SALES_RETURN').map(d => d.documentId));
  const totals = new Map<string, number>();
  for (const id of ids) {
    if (!id) throw new Error('Missing return ID');
    const res = await get<PhysicalReturn>(`/${factoryId}/return-orders/${encodeURIComponent(id)}`);
    const row = res.data;
    if (!res.success || row?.id !== id || row.factoryId !== factoryId || row.sourceOrderId !== orderId
      || row.returnType !== 'SALES_RETURN' || !row.status) throw new Error('Invalid sales return');
    if (row.status === 'REJECTED' || row.withGoods === false) continue;
    if (!Array.isArray(row.items) || !row.items.length) throw new Error('Missing return lines');
    for (const item of row.items) {
      const qty = Number(item.quantity);
      if (!item.productTypeId || !Number.isFinite(qty) || qty <= 0) throw new Error('Invalid return line');
      totals.set(item.productTypeId, (totals.get(item.productTypeId) ?? 0) + qty);
    }
  }
  return totals;
}
