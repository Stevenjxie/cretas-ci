import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
// @ts-expect-error Node CLI module is outside the browser TypeScript project.
import { readGlossary, sourceHash, validateTranslation } from '../../../scripts/i18n/catalogs.mjs';

const catalog = (path: string): Record<string, string> =>
  JSON.parse(readFileSync(resolve('src/locales', path + '.json'), 'utf8'));
const glossary = readGlossary();

describe('T1 production and quality catalogs', () => {
  it.each([
    ['production', 'en-US'],
    ['production', 'it-IT'],
    ['quality', 'en-US'],
    ['quality', 'it-IT'],
  ])('%s / %s has valid translations at the imported source revision', (module, locale) => {
    const source = catalog('zh-CN/' + module);
    const target = catalog(locale + '/' + module);
    const imported = catalog(locale + '/.source-hashes/' + module);
    const translationsByOriginal = new Map<string, string>();
    expect(Object.keys(imported).length).toBeGreaterThan(module === 'production' ? 500 : 140);
    expect(Object.keys(target).sort()).toEqual(Object.keys(source).sort());
    for (const [key, hash] of Object.entries(imported)) {
      expect(typeof source[key], key).toBe('string');
      expect(sourceHash(source[key]), key).toBe(hash);
      expect(validateTranslation(source[key], target[key], glossary, locale), key).toEqual({});
      const rendered = target[key].toLocaleLowerCase(locale);
      const previous = translationsByOriginal.get(source[key]);
      if (previous !== undefined) expect(rendered, key).toBe(previous);
      translationsByOriginal.set(source[key], rendered);
    }
  });
});
