import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, readFileSync, readdirSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import ts from 'typescript';
import { expandCatalogs } from '../../src/i18n/catalog.mjs';

export const repo = execFileSync('git', ['rev-parse', '--show-toplevel'], { encoding: 'utf8' }).trim();
export const webRoot = 'web-admin/src/locales';
export const rnRoot = 'frontend/CretasFoodTrace/src/i18n/locales';
const manifestPath = webRoot + '/locales.json';
const glossaryPath = 'backend/python/common/ai_output_glossary.json';
const variantsPath = 'web-admin/scripts/i18n/term-variants.json';
export const sourceHash = value => createHash('sha256').update(value).digest('hex');
export const liveRead = path => {
  const full = join(repo, path);
  return existsSync(full) ? readFileSync(full, 'utf8') : undefined;
};

export function gitRead(ref, ...paths) {
  // Validate the ref once so a missing file is distinct from an invalid revision.
  const sha = execFileSync('git', ['rev-parse', '--verify', ref + '^{commit}'], { cwd: repo, encoding: 'utf8' }).trim();
  const files = new Set(execFileSync('git', ['ls-tree', '-r', '--name-only', '-z', sha, '--', webRoot, glossaryPath,
    variantsPath, ...paths], { cwd: repo, encoding: 'utf8' }).split('\0').filter(Boolean));
  const cache = new Map();
  const read = path => {
    if (!files.has(path)) return undefined;
    if (!cache.has(path)) cache.set(path, execFileSync('git', ['show', sha + ':' + path], { cwd: repo, encoding: 'utf8' }));
    return cache.get(path);
  };
  read.paths = files;
  return read;
}

export const parseJson = (raw, path) => {
  try {
    return JSON.parse(raw);
  } catch (error) {
    throw new Error(path + ': ' + error.message);
  }
};

export function writeJson(path, data) {
  const tmp = path + '.' + process.pid + '.tmp';
  writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { flag: 'wx' });
  renameSync(tmp, path);
}

export function canonicalCode(code) {
  try {
    if (typeof code === 'string' && /^[a-z]{2,3}(?:-[A-Za-z0-9]{2,8})+$/.test(code)) {
      return Intl.getCanonicalLocales(code)[0];
    }
  } catch {
    // Report malformed BCP 47 tags consistently below.
  }
  throw new Error('Invalid locale code: ' + code);
}

export function readManifest(read = liveRead) {
  const manifest = parseJson(read(manifestPath), manifestPath);
  const { defaultLocale, locales, pseudoLocale } = manifest;
  if (!Array.isArray(locales)) throw new Error('locales.json: expected locales array');
  const entries = new Map();
  for (const entry of locales) {
    const { code, name, fallback, element, nuxt, intl, status, modelName } = entry;
    if (typeof modelName !== 'string' || !modelName.trim()) throw new Error('locales.json: missing modelName for ' + code);
    if (canonicalCode(code) !== code || entries.has(code) || typeof name !== 'string' || !name.trim() ||
        !/^[a-z0-9-]+$/.test(element ?? '') || !/^[a-z0-9_]+$/.test(nuxt ?? '') ||
        typeof intl !== 'string' || !Intl.getCanonicalLocales(intl).length ||
        !['enabled', 'draft'].includes(status) || (fallback !== null && typeof fallback !== 'string')) {
      throw new Error('locales.json: invalid or duplicate entry ' + code);
    }
    entries.set(code, entry);
  }
  if (pseudoLocale !== undefined && (canonicalCode(pseudoLocale) !== pseudoLocale || entries.has(pseudoLocale))) {
    throw new Error('locales.json: pseudoLocale must be a distinct canonical locale code');
  }
  if (entries.get(defaultLocale)?.status !== 'enabled' || entries.get(defaultLocale)?.fallback !== null) {
    throw new Error('locales.json: default locale must be enabled and have a null fallback');
  }
  for (const entry of locales) {
    const seen = new Set();
    let current = entry;
    while (current.code !== defaultLocale) {
      const next = entries.get(current.fallback);
      if (!next || seen.has(current.code) || (entry.status === 'enabled' && next.status !== 'enabled')) {
        throw new Error('locales.json: invalid fallback chain for ' + entry.code);
      }
      seen.add(current.code);
      current = next;
    }
  }
  return manifest;
}

export function modulesIn(root, source, read = liveRead) {
  const folder = root + '/' + source + '/';
  const names = read.paths
    ? [...read.paths].filter(path => path.startsWith(folder)).map(path => path.slice(folder.length))
    : readdirSync(join(repo, root, source));
  return names
    .filter(name => /^[\w-]+\.json$/.test(name)).map(name => name.slice(0, -5)).sort();
}

export function readFlat(path, read = liveRead) {
  const raw = read(path);
  if (raw === undefined) return {};
  expandCatalogs({ [path]: raw });
  return parseJson(raw, path);
}

export function flatten(node, prefix = '', result = new Map()) {
  if (!node || typeof node !== 'object' || Array.isArray(node)) throw new Error('Expected a JSON object');
  for (const [key, value] of Object.entries(node)) {
    const path = prefix ? prefix + '.' + key : key;
    if (value && typeof value === 'object' && !Array.isArray(value)) flatten(value, path, result);
    else {
      if (result.has(path)) throw new Error('Duplicate key ' + path);
      result.set(path, value);
    }
  }
  return result;
}

export function catalogLines(path, raw) {
  const ast = ts.parseJsonText(path, raw);
  const lines = new Map();
  const visit = (node, prefix = '') => {
    if (!ts.isObjectLiteralExpression(node)) return;
    for (const property of node.properties) {
      if (!ts.isPropertyAssignment(property) || !ts.isStringLiteral(property.name)) continue;
      const key = prefix ? prefix + '.' + property.name.text : property.name.text;
      if (lines.has(key)) throw new Error(path + ': repeated key ' + key);
      lines.set(key, ast.getLineAndCharacterOfPosition(property.name.getStart(ast)).line + 1);
      visit(property.initializer, key);
    }
  };
  visit(ast.statements[0]?.expression ?? ast);
  return lines;
}

export function readGlossary(read = liveRead, extra = {}) {
  const official = parseJson(read(glossaryPath), glossaryPath);
  // Keep the longer concept from being validated as a finished product.
  official['半成品'] ??= {};
  const variants = parseJson(read(variantsPath) ?? '{}', variantsPath);
  for (const [term, translations] of Object.entries(extra)) {
    official[term] = { ...translations, ...official[term] };
  }
  for (const [term, forms] of Object.entries(variants)) {
    if (official[term]) official[term].variants = forms;
  }
  return official;
}

const tokenPattern = /\{\{\s*([\w.$-]+)\s*\}\}|\{([\w.$-]+)\}/gu;
export function placeholders(value) {
  return [...value.matchAll(tokenPattern)].map(([token]) => token.replace(/\s/g, '')).sort();
}

const normalize = value => value.normalize('NFKC').toLowerCase().trim();
const words = value => normalize(value).match(/[\p{L}\p{N}]+/gu)?.join(' ') ?? '';
const includesTerm = (value, term) => (' ' + words(value) + ' ').includes(' ' + words(term) + ' ');

export function termsFor(source, glossary, locale) {
  const result = [];
  // Prefer the longer term when a shorter term is contained in it.
  let rest = source;
  for (const term of Object.keys(glossary).sort((a, b) => b.length - a.length)) {
    if (!rest.includes(term)) continue;
    const entry = glossary[term];
    const variants = (entry.variants?.[locale] ?? []).flatMap(variant => {
      if (typeof variant === 'string') return [variant];
      return source.includes(variant.source) ? [variant.translation] : [];
    });
    result.push({ term, translation: entry[locale] ?? entry[locale.split('-')[0]] ?? null,
      variants, disallowed: entry.disallowed?.[locale] ?? [] });
    rest = rest.replaceAll(term, '');
  }
  return result;
}

export function validateTranslation(source, value, glossary, locale) {
  const problems = {};
  if (typeof value !== 'string' || !value.trim()) return { empty: '译文必须是非空字符串' };
  if (String(placeholders(source)) !== String(placeholders(value))) problems.placeholder = '占位符不一致';
  // Permit numeric and punctuation-only entries to retain the source.
  if (/\p{Script=Han}/u.test(value.replace(tokenPattern, ''))) problems.sourceText = '译文含源语言汉字';
  for (const { term, translation, variants, disallowed } of termsFor(source, glossary, locale)) {
    const approved = translation ? [translation, ...variants] : [];
    const remaining = approved.reduce((text, wording) => text.replaceAll(' ' + words(wording) + ' ', ' '), ' ' + words(value) + ' ');
    for (const banned of disallowed) {
      // Some disallowed phrases are prefixes of the canonical term.
      if (includesTerm(remaining, banned)) (problems.terminology ??= []).push(term + '：禁用译法 ' + banned);
    }
    if (translation && !approved.some(wording => includesTerm(value, wording))) {
      (problems.terminology ??= []).push(term + '：应使用 ' + translation);
    }
  }
  return problems;
}

export const hashPath = (root, locale, module) => root + '/' + locale + '/.source-hashes/' + module + '.json';
export const catalogPath = (root, locale, module) => root + '/' + locale + '/' + module + '.json';
export const manifestFile = join(repo, manifestPath);
