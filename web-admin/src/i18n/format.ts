import { effectiveLocale } from './preferences';
import { localeChain } from './localeRegistry';

const intlLocale = () => localeChain(effectiveLocale.value).map(entry => entry.intl);

export function localeNumber(value: number, options?: Intl.NumberFormatOptions): string {
  return new Intl.NumberFormat(intlLocale(), {
    useGrouping: true,
    ...(options ?? { maximumFractionDigits: 20 }),
  }).format(value);
}

export function localeDate(value: Date, options: Intl.DateTimeFormatOptions = { dateStyle: 'medium' }): string {
  return new Intl.DateTimeFormat(intlLocale(), options).format(value);
}

export function localeDateTime(value: string | Date | null | undefined): string {
  if (!value) return '-';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return String(value);
  return localeDate(date, { dateStyle: 'short', timeStyle: 'medium' });
}
