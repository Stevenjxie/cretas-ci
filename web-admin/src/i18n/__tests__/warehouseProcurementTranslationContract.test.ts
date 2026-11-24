import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
// @ts-expect-error Node CLI module is outside the browser TypeScript project.
import { readGlossary, sourceHash, validateTranslation } from '../../../scripts/i18n/catalogs.mjs';

const catalog = (path: string): Record<string, string> =>
  JSON.parse(readFileSync(resolve('src/locales', path + '.json'), 'utf8'));
const glossary = readGlossary();

describe('warehouse and procurement translation catalogs', () => {
  it.each(['en-US', 'it-IT'])('%s preserves keys, interpolations and shared terms', (locale) => {
    const translations = new Map<string, string>();
    for (const [module, minimumImported] of [['warehouse', 785], ['procurement', 320]] as const) {
      const source = catalog('zh-CN/' + module);
      const target = catalog(locale + '/' + module);
      const fingerprints = catalog(locale + '/.source-hashes/' + module);
      expect(Object.keys(target).sort()).toEqual(Object.keys(source).sort());
      expect(Object.keys(fingerprints).length).toBeGreaterThanOrEqual(minimumImported);
      for (const [key, original] of Object.entries(source)) {
        expect(target[key].trim(), key).not.toBe('');
        expect(target[key], key).not.toMatch(/\p{Script=Han}/u);
        if (!(key in fingerprints)) continue;
        expect(sourceHash(original), key).toBe(fingerprints[key]);
        expect(validateTranslation(original, target[key], glossary, locale), key).toEqual({});
        const current = target[key].toLocaleLowerCase(locale);
        const previous = translations.get(original);
        if (previous !== undefined) expect(current, key).toBe(previous);
        translations.set(original, current);
      }
    }
  });
});
