/**
 * 成本损耗异常页 (B532) 的筛选、负数判定与 AI 提问。
 * 负成本是录入异常，不按普通数字显示；成本不可靠的工单带原始值说明 (B531)。
 */
import type { ExternalMaterialIssue, ExternalWorkOrderCost } from '@/api/smartbi/factoryGold';

type Translate = (key: string, values?: Record<string, string | number>) => string;
interface Searchable { productCode: string; productName: string | null; workOrderCode?: string | null }

export const isNegative = (value: number | null | undefined) => typeof value === 'number' && value < 0;

/** Case-insensitive match on product name, product code or work-order code; empty query matches everything. */
export function costRowFilter(query: string): (row: Searchable) => boolean {
  const needle = query.trim().toLocaleLowerCase().replace(/\s+/g, '');
  if (!needle) return () => true;
  return row => [row.productName, row.productCode, row.workOrderCode]
    .some(value => !!value && value.toLocaleLowerCase().replace(/\s+/g, '').includes(needle));
}

export function orderIssues(issues: readonly ExternalMaterialIssue[], workOrderCode: string): ExternalMaterialIssue[] {
  return issues.filter(row => row.workOrderCode === workOrderCode);
}

const MAX_QUESTION = 1000;
const num = (value: number | null | undefined) => value === null || value === undefined ? '—' : String(Math.round(value * 10000) / 10000);

export function orderAiQuestion(order: ExternalWorkOrderCost, issues: readonly ExternalMaterialIssue[], t: Translate): string {
  const lines = issues.slice(0, 8).map(row => t('common.blacklakeCost.ai.line', {
    line: row.lineId, material: row.materialName || row.materialCode, quantity: num(row.quantity), unit: row.unit ?? '',
    price: num(row.negativeUnitPrice ?? row.effectiveUnitPrice), amount: num(row.issueCost),
  })).join('；');
  const question = t(order.costUnreliable ? 'common.blacklakeCost.ai.unreliableQuestion' : 'common.blacklakeCost.ai.question', {
    code: order.workOrderCode, product: order.productName || order.productCode, date: order.costDate,
    total: num(order.totalCost ?? order.rawTotalCost), material: num(order.materialCost ?? order.rawMaterialCost), labor: num(order.laborCost),
  });
  return (lines ? `${question}\n${t('common.blacklakeCost.ai.issues', { lines })}` : question).slice(0, MAX_QUESTION);
}
