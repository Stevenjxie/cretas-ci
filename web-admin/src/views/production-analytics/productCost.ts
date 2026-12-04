import { costMoney } from './costMoney';

export interface CostMask { priceMasked?: boolean; secretMasked?: boolean }
export function productCostCell(value: number | null | undefined, mask: CostMask, labels: { price: string; secret: string }, detail = false): string {
  if (mask.secretMasked) return labels.secret;
  if (mask.priceMasked) return labels.price;
  return detail && value != null ? `¥${value}` : costMoney(value);
}
