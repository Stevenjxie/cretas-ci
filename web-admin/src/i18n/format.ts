import { effectiveLocale } from './preferences';

export function localeNumber(value: number, options?: Intl.NumberFormatOptions): string {
  return new Intl.NumberFormat(effectiveLocale.value, {
    useGrouping: true,
    ...(options ?? { maximumFractionDigits: 20 }),
  }).format(value);
}

export function localeDate(value: Date, options: Intl.DateTimeFormatOptions = { dateStyle: 'medium' }): string {
  return new Intl.DateTimeFormat(effectiveLocale.value, options).format(value);
}

export function localeDateTime(value: string | Date | null | undefined): string {
  if (!value) return '-';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return String(value);
  return localeDate(date, { dateStyle: 'short', timeStyle: 'medium' });
}
