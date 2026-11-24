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
