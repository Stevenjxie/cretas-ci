import { formatNumberWithCommas } from './formatters';

/** A masked or absent price must never look like a real zero. */
export function formatVisibleOrderAmount(value: number | string | null | undefined, unavailable = '金额未提供'): string {
  if (value == null || (typeof value === 'string' && value.trim() === '') || !Number.isFinite(Number(value))) {
    return unavailable;
  }
  return `¥${formatNumberWithCommas(Number(value))}`;
}
