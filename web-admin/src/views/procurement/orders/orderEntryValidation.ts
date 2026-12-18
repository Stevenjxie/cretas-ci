import { toDateString } from '@/utils/dateFormat';
import { useT } from '@/i18n-pilot/useT';

export const ORDER_QUANTITY_MIN = 0.01;

export function quantityIsValid(value: number | null | undefined, minimum = ORDER_QUANTITY_MIN): boolean {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 && value >= minimum;
}

type Confirm = (message: string, title: string, options: {
  type: 'warning';
  confirmButtonText: string;
  cancelButtonText: string;
}) => Promise<unknown>;

export async function confirmPastDelivery(date: string | null | undefined, confirm: Confirm): Promise<boolean> {
  if (!date || date >= toDateString(new Date())) return true;
  try {
    const { t } = useT();
    await confirm(t('validation.order.pastDelivery', { date }), t('validation.order.confirmDeliveryTitle'), {
      type: 'warning',
      confirmButtonText: t('validation.order.continue'),
      cancelButtonText: t('validation.order.back'),
    });
    return true;
  } catch {
    return false;
  }
}

/**
 * HTML date 控件通常会返回 YYYY-MM-DD，但手工粘贴/浏览器兼容模式仍可能
 * 把 6 位年份送进模型。提交前显式校验格式及日历日期，避免采购单落入
 * 无法排序/筛选的日期值。
 */
export function isValidDateValue(value: string | null | undefined, required: boolean): boolean {
  if (!value?.trim()) return !required;
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const [year, month, day] = value.split('-').map(Number);
  if (year === 0) return false;
  const date = new Date(0);
  date.setUTCFullYear(year, month - 1, day);
  return date.getUTCFullYear() === year
    && date.getUTCMonth() === month - 1
    && date.getUTCDate() === day;
}
