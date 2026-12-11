/**
 * 三价对比看板: 标准成本里的制费说明 (B520)。
 *
 * 后端口径: 单位制费 = overheadMonth 当月固定制费合计 ÷ 当月同单位完工成品数量。
 * 当月无完工时后端回 overheadUnitCost = null + overheadStatus = NO_COMPLETIONS,
 * 这里显示原因, 不把它显示成 ¥0.00。无价格权限 (HIDDEN_BY_PERMISSION) 时不显示任何制费信息。
 */
export interface ThreePriceOverheadFields {
  unit?: string | null;
  overheadUnitCost?: number | null;
  overheadStatus?: string | null;
  overheadMonth?: string | null;
}

export const OVERHEAD_NO_COMPLETIONS_TEXT = '本月无完工，制费无法分摊';

export interface OverheadNote {
  text: string;
  /** warn = 没能分摊, 需要让人看到; info = 正常说明 */
  tone: 'info' | 'warn';
}

export function overheadNote(row: ThreePriceOverheadFields): OverheadNote | null {
  switch (row.overheadStatus) {
    case 'ALLOCATED': {
      if (row.overheadUnitCost == null) return null;
      const unit = row.unit ? `/${row.unit}` : '';
      const month = row.overheadMonth ? `（${row.overheadMonth}）` : '';
      return { text: `含制费 ¥${Number(row.overheadUnitCost).toFixed(2)}${unit}${month}`, tone: 'info' };
    }
    case 'NO_COMPLETIONS':
      return { text: OVERHEAD_NO_COMPLETIONS_TEXT, tone: 'warn' };
    case 'PRODUCT_UNIT_MISSING':
      return { text: '产品没有计量单位，制费无法分摊', tone: 'warn' };
    default:
      // NOT_CONFIGURED / NOT_APPLICABLE / HIDDEN_BY_PERMISSION / 旧版后端无此字段: 不显示
      return null;
  }
}
