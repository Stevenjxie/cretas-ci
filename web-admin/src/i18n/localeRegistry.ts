import manifest from '../locales/locales.json';
import { pseudoLocale } from './pseudoLocale';

export const defaultLocale = manifest.defaultLocale;
export const localeOptions = manifest.locales.filter(entry =>
  entry.status === 'enabled' || (import.meta.env.DEV && entry.status === 'draft'),
);

const byCode = new Map(localeOptions.map(entry => [entry.code, entry]));
if (import.meta.env.DEV) {
  const defaultEntry = byCode.get(defaultLocale)!;
  const entry = { ...defaultEntry, code: pseudoLocale, fallback: defaultLocale, name: 'Pseudo (' + pseudoLocale + ')', status: 'draft' };
  localeOptions.push(entry);
  byCode.set(entry.code, entry);
}

export function localeChain(code: string) {
  const chain = [];
  const seen = new Set<string>();
  for (let entry = byCode.get(code) ?? byCode.get(defaultLocale); entry && !seen.has(entry.code);
    entry = byCode.get(entry.fallback ?? '')) {
    chain.push(entry);
    seen.add(entry.code);
  }
  return chain;
}
