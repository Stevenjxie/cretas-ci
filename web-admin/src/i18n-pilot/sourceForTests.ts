import { useT } from './useT';

/** Resolve actual page references when source tests assert specific UI copy. */
export function sourceWithChinese(source: string): string {
  const { zh } = useT();
  return source
    .replace(/\{\{\s*(?:t|localize)\('([\w.]+)'\)\s*\}\}/g, (_, key: string) => zh(key))
    .replace(/:([\w-]+)="(?:t|localize)\('([\w.]+)'\)"/g, (_, attribute: string, key: string) => `${attribute}="${zh(key)}"`)
    .replace(/\b(?:t|localize)\('([\w.]+)'\)/g, (_, key: string) => `'${zh(key)}'`);
}
