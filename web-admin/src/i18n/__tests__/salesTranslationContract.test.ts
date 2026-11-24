import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
// @ts-expect-error The Node CLI module is outside the browser TypeScript project.
import { readGlossary, sourceHash, validateTranslation } from '../../../scripts/i18n/catalogs.mjs';

function catalog(locale: string, fingerprints = false): Record<string, string> {
  return JSON.parse(readFileSync(`src/locales/${locale}/${fingerprints ? '.source-hashes/' : ''}sales.json`, 'utf8'));
}

const glossary = readGlossary();
const chinese = catalog('zh-CN');
const english = catalog('en-US');
const italian = catalog('it-IT');

describe('sales translation catalogs', () => {
  it.each([
    ['en-US', english],
    ['it-IT', italian],
  ] as const)('%s preserves keys, placeholders and terminology', (locale, target) => {
    const fingerprints = catalog(locale, true);
    expect(Object.keys(target).sort()).toEqual(Object.keys(chinese).sort());
    expect(Object.keys(fingerprints).length).toBeGreaterThanOrEqual(470);
    const translated = new Map<string, string>();
    for (const [key, source] of Object.entries(chinese)) {
      expect(validateTranslation(source, target[key], glossary, locale), key).toEqual({});
      if (key in fingerprints) expect(fingerprints[key], key).toBe(sourceHash(source));
      const sameSource = translated.get(source);
      const normalized = target[key].trim().replace(/:$/, '').toLocaleLowerCase(locale);
      if (sameSource !== undefined) expect(normalized, key).toBe(sameSource);
      translated.set(source, normalized);
    }
  });

  it('keeps only brand names identical across English and Italian', () => {
    const brands = new Set(['WeChat', 'Alipay']);
    for (const key of Object.keys(chinese)) {
      if (english[key] === italian[key]) expect(brands.has(english[key]), key).toBe(true);
    }
  });
});