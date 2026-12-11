/**
 * 三价对比看板: 标准成本旁的制费说明 (B520)。
 *
 * 后端口径:
 * - 单位制费 = overheadMonth 该月固定制费合计 ÷ 该月同单位完工成品数量, 单列展示;
 * - standardCost / 偏差% / 超支标记 仍是料 + 人工, 不含制费 (实际成本里没有分摊的制费, 含进去会让超支报警变弱);
 *   含制费的合计在 standardCostWithOverhead, 只展示、不参与偏差;
 * - 接口没有期间入参, 默认取上一个已结束月 (overheadMonthBasis = LAST_CLOSED_MONTH);
 * - 该月无完工时后端回 overheadUnitCost = null + overheadStatus = NO_COMPLETIONS,
 *   这里显示原因和所用月份, 不把它显示成 ¥0.00;
 * - 无价格权限 (HIDDEN_BY_PERMISSION) 时不显示任何制费信息。
 *
 * 文案全部走词条 (common.bizHub.cost.overhead*), 月份和金额用插值参数。
 */
import { i18n } from '@/i18n';

export interface ThreePriceOverheadFields {
  unit?: string | null;
  overheadUnitCost?: number | null;
  standardCostWithOverhead?: number | null;
  overheadStatus?: string | null;
  overheadMonth?: string | null;
  overheadMonthBasis?: string | null;
}

export interface OverheadNote {
  text: string;
  /** warn = 没能分摊, 需要让人看到; info = 正常说明 */
  tone: 'info' | 'warn';
}

const t = (key: string, params: Record<string, unknown> = {}): string => i18n.global.t(key, params);

/** 所用月份的说法: 默认月说「上月」并带出具体月份; 调用方指定的月份直接写月份。 */
export function overheadMonthLabel(row: ThreePriceOverheadFields): string {
  const month = row.overheadMonth || '';
  if (row.overheadMonthBasis === 'LAST_CLOSED_MONTH') {
    return month
      ? t('common.bizHub.cost.overheadBasisLastClosed', { month })
      : t('common.bizHub.cost.overheadBasisLastClosedUnknown');
  }
  return month || t('common.bizHub.cost.overheadBasisUnknown');
}

function money(value: number, unit?: string | null): string {
  return `¥${Number(value).toFixed(2)}${unit ? `/${unit}` : ''}`;
}

export function overheadNote(row: ThreePriceOverheadFields): OverheadNote | null {
  switch (row.overheadStatus) {
    case 'ALLOCATED': {
      if (row.overheadUnitCost == null) return null;
      const amount = money(row.overheadUnitCost, row.unit);
      const basis = overheadMonthLabel(row);
      const text = row.standardCostWithOverhead == null
        ? t('common.bizHub.cost.overheadAllocated', { amount, basis })
        : t('common.bizHub.cost.overheadAllocatedWithTotal', {
          amount, total: money(row.standardCostWithOverhead, row.unit), basis,
        });
      return { text, tone: 'info' };
    }
    case 'NO_COMPLETIONS': {
      const requestedMonth = row.overheadMonthBasis === 'LAST_CLOSED_MONTH' ? '' : row.overheadMonth || '';
      const text = requestedMonth
        ? t('common.bizHub.cost.overheadNoCompletionsInMonth', { month: requestedMonth })
        : t('common.bizHub.cost.overheadNoCompletions', { basis: overheadMonthLabel(row) });
      return { text, tone: 'warn' };
    }
    case 'PRODUCT_UNIT_MISSING':
      return { text: t('common.bizHub.cost.overheadUnitMissing'), tone: 'warn' };
    default:
      // NOT_CONFIGURED / NOT_APPLICABLE / HIDDEN_BY_PERMISSION / 旧版后端无此字段: 不显示
      return null;
  }
}
