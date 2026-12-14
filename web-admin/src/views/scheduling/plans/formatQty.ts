import { defaultLocale } from '@/i18n/localeRegistry';

export function formatQty(value: number | null | undefined) {
  if (value === null || value === undefined || !Number.isFinite(Number(value))) return '—';
  return Number(value).toLocaleString(defaultLocale, { maximumFractionDigits: 2 });
}
