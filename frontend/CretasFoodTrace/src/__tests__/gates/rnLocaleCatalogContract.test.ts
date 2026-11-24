import fs from 'node:fs';
import path from 'node:path';
import { DEFAULT_LANGUAGE, localeOptions, matchDeviceLanguage, nextLanguage, intlLocale } from '../../i18n/locales';
import { resources } from '../../i18n/resources';
import { NAMESPACES } from '../../i18n/types';

const app = path.resolve(__dirname, '../../..');
const repo = path.resolve(app, '../..');
const localeManifestPath = 'web-admin/src/locales/locales.json';
const glossaryPath = 'backend/python/common/ai_output_glossary.json';
const platformKeys = new Set(['common.sessionExpired', 'errors.loadFailed']);
const han = /\p{Script=Han}/u;
const tokens = /\{\{[^{}]*\}\}|\{[^{}]*\}|<\/?[^<>\n]+>|\n/g;
const plural = /^(.*?)(_ordinal)?_(zero|one|two|few|many|other)$/;
// English omits these suffixes because their callers concatenate them with a number.
const emptySuffixes = new Set(['en-US/common:units.people', 'en-US/home:date.day']);
const glossary: Record<string, { disallowed?: Record<string, string[]> }> = JSON.parse(
  fs.readFileSync(path.join(repo, glossaryPath), 'utf8'),
);

function flatten(node: unknown, prefix = ''): Map<string, unknown> {
  if (!node || typeof node !== 'object' || Array.isArray(node)) {
    throw new Error('Catalog branches must be JSON objects: ' + prefix);
  }
  return new Map(Object.entries(node).flatMap(([key, value]) => {
    const full = prefix ? prefix + '.' + key : key;
    return value && typeof value === 'object'
      ? [...flatten(value, full)]
      : [[full, value] as [string, unknown]];
  }));
}

function interpolation(value: string): string {
  return JSON.stringify((value.match(tokens) ?? []).map(token => token.trim()).sort());
}

function words(value: string): string {
  return ' ' + (value.toLowerCase().match(/[\p{L}\p{N}]+/gu) ?? []).join(' ') + ' ';
}

test('RN Gate registers both external catalog inputs for push and PR changes', () => {
  const workflow = fs.readFileSync(path.join(repo, '.github/workflows/rn-gate.yml'), 'utf8');
  const push = workflow.split(/^  push:\s*$/m)[1]?.split(/^ {0,2}\S/m)[0] ?? '';
  const paths = push.split(/^    paths:\s*$/m)[1]?.split(/^ {0,4}\S/m)[0] ?? '';
  const pushPaths = Array.from(paths.matchAll(/^      - ['"]?([^'"#\s]+)['"]?\s*(?:#.*)?$/gm), match => match[1]);
  const triggerPaths = fs.readFileSync(path.join(repo, 'scripts/ci/trigger-paths/rn-gate.txt'), 'utf8')
    .split(/\r?\n/)
    .map(line => line.replace(/\s+#.*$/, '').trim());
  const catalogInputs = expect.arrayContaining([localeManifestPath, glossaryPath]);

  expect({ pushPaths, triggerPaths }).toEqual({ pushPaths: catalogInputs, triggerPaths: catalogInputs });
});

test('the RN build copies the canonical manifest byte for byte', () => {
  const original = fs.readFileSync(path.join(repo, localeManifestPath));
  const generated = fs.readFileSync(path.join(app, 'src/i18n/generated/locales.json'));
  expect(generated.equals(original)).toBe(true);
  const enabled: { code: string; name: string; intl: string; status: string }[] =
    JSON.parse(original.toString('utf8')).locales.filter((entry: { status: string }) => entry.status === 'enabled');
  expect(localeOptions).toEqual(enabled);
  expect(Object.keys(resources)).toEqual(expect.arrayContaining(enabled.map(entry => entry.code)));
  for (const [index, entry] of enabled.entries()) {
    expect(matchDeviceLanguage(entry.code.toLowerCase())).toBe(entry.code);
    expect(nextLanguage(entry.code)).toBe(enabled[(index + 1) % enabled.length]?.code);
    expect(intlLocale(entry.code)).toBe(entry.intl);
  }
});

test('all in-scope enabled catalogs preserve keys, interpolation, plural families and terminology', () => {
  const source = resources[DEFAULT_LANGUAGE];
  if (!source) throw new Error('No default language catalogs: ' + DEFAULT_LANGUAGE);
  const issues: string[] = [];
  for (const { code } of localeOptions) {
    if (code === DEFAULT_LANGUAGE) continue;
    const bannedTerms = Object.entries(glossary).flatMap(([term, entry]) =>
      (entry.disallowed?.[code] ?? []).map(form => ({ term, form: words(form) })));
    for (const [namespace, catalog] of Object.entries(source)) {
      const expected = flatten(catalog);
      const actual = flatten(resources[code]?.[namespace] ?? {});
      const required = namespace === 'platform' ? platformKeys : new Set(expected.keys());
      const fail = (key: string, problem: string) => issues.push(code + '/' + namespace + ':' + key + ' ' + problem);
      for (const key of required) {
        if (!actual.has(key)) fail(key, 'missing key');
      }
      const families = new Set<string>();
      for (const [key, value] of actual) {
        if (namespace === 'platform' && !platformKeys.has(key)) continue;
        const omittedSuffix = value === '' && emptySuffixes.has(code + '/' + namespace + ':' + key);
        if (typeof value !== 'string' || (!value.trim() && !omittedSuffix)) {
          fail(key, 'empty or invalid translation');
          continue;
        }
        const suffix = key.match(plural);
        const original = expected.get(key) ?? (suffix?.[1] && expected.get(suffix[1]));
        if (typeof original === 'string' && interpolation(original) !== interpolation(value)) {
          fail(key, 'placeholder mismatch');
        }
        if (han.test(value)) fail(key, 'contains Han characters');
        if (typeof original === 'string') {
          const text = words(value.replace(tokens, ''));
          for (const { term, form } of bannedTerms) {
            if (original.includes(term) && text.includes(form)) fail(key, 'disallowed terminology: ' + form.trim());
          }
        }
        if (code.split('-')[0] === 'it' && /(?<![\p{L}\p{N}_])IA(?![\p{L}\p{N}_])/u.test(value)) {
          fail(key, 'use AI in Italian');
        }
        if (suffix?.[1] && !suffix[2] && suffix[3] !== 'zero') families.add(suffix[1]);
      }
      const requiredCategories = new Set(new Intl.PluralRules(code).resolvedOptions().pluralCategories);
      for (const key of families) {
        for (const category of ['one', 'other'] as const) {
          if (!requiredCategories.has(category)) continue;
          const variant = key + '_' + category;
          if (!actual.has(variant)) fail(variant, 'missing plural form');
        }
      }
    }
  }
  expect(Object.keys(source).sort()).toEqual([...NAMESPACES].sort());
  expect(issues).toEqual([]);
});
