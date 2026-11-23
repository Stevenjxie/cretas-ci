import { execFileSync } from 'node:child_process';
import { mkdirSync, readFileSync } from 'node:fs';
import { basename, dirname, join, resolve } from 'node:path';
import { parseArgs } from 'node:util';
import { expandCatalogs } from '../../src/i18n/catalog.mjs';
import { canonicalCode, catalogLines, catalogPath, flatten, gitRead, hashPath, liveRead, manifestFile, modulesIn, parseJson,
  placeholders, readFlat, readGlossary, readManifest, repo, rnRoot, sourceHash, termsFor, validateTranslation,
  webRoot, writeJson } from './catalogs.mjs';
import { catalogStatus } from './status.mjs';

const [command, ...args] = process.argv.slice(2);
const options = Object.fromEntries(['locale', 'module', 'limit', 'offset', 'out', 'input', 'name', 'fallback',
  'element', 'nuxt', 'intl', 'modelName', 'glossary', 'base'].map(key => [key, { type: 'string' }]));
options['dry-run'] = { type: 'boolean' };
options.rn = { type: 'boolean' };

function getSource(root, locale, module) {
  const path = catalogPath(root, locale, module);
  if (root === webRoot) return new Map(Object.entries(readFlat(path)));
  const raw = liveRead(path);
  if (raw === undefined) throw new Error('Source namespace not found: ' + path);
  return flatten(parseJson(raw, path));
}

function translationSource(source, key, root, locale) {
  const original = source.get(key);
  if (original !== undefined || root !== rnRoot) return original;
  const plural = key.match(/^(.*?)(_ordinal)?_(zero|one|two|few|many|other)$/);
  if (!plural) return undefined;
  const [, base, ordinal, category] = plural;
  const rules = new Intl.PluralRules(locale, { type: ordinal ? 'ordinal' : 'cardinal' });
  if (!rules.resolvedOptions().pluralCategories.includes(category)) return undefined;
  return source.get(base) ?? source.get(base + (ordinal ?? '') + '_other');
}

function recordsFrom(raw, path, root) {
  const input = parseJson(raw, path);
  if (Array.isArray(input?.entries)) {
    const records = new Map();
    for (const { key, translation, sourceHash: hash } of input.entries) {
      if (typeof key !== 'string' || records.has(key)) throw new Error('Invalid or repeated key: ' + key);
      records.set(key, { translation, hash });
    }
    return records;
  }
  if (root === webRoot && input && Object.values(input).every(value => typeof value === 'string')) {
    // Reject duplicate, unsafe and prefix-conflicting keys before writing any of them.
    expandCatalogs({ [path]: raw });
  }
  catalogLines(path, raw);
  return new Map([...flatten(input)].map(([key, translation]) => [key, { translation }]));
}

function referenceLines(keys, root) {
  const found = new Map();
  if (!keys.size) return found;
  const sourceRoot = root === webRoot ? 'web-admin/src' : 'frontend/CretasFoodTrace/src';
  const paths = execFileSync('git', ['ls-files', '-z', '--', sourceRoot], { cwd: repo, encoding: 'utf8' }).split('\0');
  for (const path of paths) {
    if (!/\.(?:vue|[jt]sx?)$/.test(path) || /(?:\/__tests__\/|\.(?:spec|test)\.)/.test(path)) continue;
    liveRead(path)?.split('\n').forEach((line, index) => {
      for (const [, key] of line.matchAll(/['"]([\w.-]+)['"]/g)) {
        if (!keys.has(key)) continue;
        if (!found.has(key)) found.set(key, []);
        found.get(key).push({ file: path, line: index + 1 });
      }
    });
  }
  return found;
}

function indexLines(root, locale, module) {
  const path = catalogPath(root, locale, module);
  return { path, result: catalogLines(path, liveRead(path) ?? '{}') };
}

function positiveInt(value, fallback, min) {
  if (value === undefined) return fallback;
  if (!/^\d+$/.test(value) || !Number.isSafeInteger(Number(value)) || Number(value) < min) {
    throw new Error('Invalid limit or offset: ' + value);
  }
  return Number(value);
}

function exportPack(config, manifest, locale, root, glossary, previous) {
  const modules = modulesIn(root, manifest.defaultLocale);
  if (config.module && !modules.includes(config.module)) throw new Error('Unknown module: ' + config.module);
  const chosen = config.module ? [config.module] : modules;
  const rows = root === webRoot ? catalogStatus({ manifest, glossary, previous, modules: chosen }) : [];
  const records = [];
  for (const module of chosen) {
    const source = getSource(root, manifest.defaultLocale, module);
    const targetPath = catalogPath(root, locale, module);
    const raw = liveRead(targetPath);
    const target = root === rnRoot && raw ? flatten(parseJson(raw, targetPath)) : new Map();
    const webIssues = rows.find(row => row.code === locale && row.module === module)?.issues;
    const { path, result } = indexLines(root, manifest.defaultLocale, module);
    for (const [key, value] of source) {
      if (typeof value !== 'string') continue;
      const existing = target.get(key);
      const problems = root === webRoot ? webIssues?.[key] :
        existing === undefined ? { missing: '缺译文' } : validateTranslation(value, existing, glossary, locale);
      if (!problems || !Object.keys(problems).length) continue;
      records.push({ module, key, source: value, sourceHash: sourceHash(value), translation: '',
        references: [{ file: path, line: result.get(key) ?? 1 }],
        placeholders: placeholders(value), terminology: termsFor(value, glossary, locale), problems });
    }
  }
  const offset = positiveInt(config.offset, 0, 0);
  const limit = positiveInt(config.limit, records.length, 1);
  const entries = records.slice(offset, offset + limit);
  const refs = referenceLines(new Set(entries.map(entry => entry.key)), root);
  for (const entry of entries) entry.references.unshift(...(refs.get(entry.key) ?? []));
  const pack = { version: 1, sourceLocale: manifest.defaultLocale, locale, target: root === rnRoot ? 'rn' : 'web',
    total: records.length, offset, entries };
  if (config.out) writeJson(resolve(config.out), pack);
  else console.log(JSON.stringify(pack, null, 2));
  if (config.out) console.log('Exported ' + entries.length + '/' + records.length + ' entries to ' + config.out);
}

function importPack(config, manifest, root, glossary) {
  if (!config.input) throw new Error('import requires --input FILE');
  const raw = readFileSync(config.input, 'utf8');
  const pkg = parseJson(raw, config.input);
  const name = basename(config.input).match(/^(web-)?([\w-]+)\.([A-Za-z0-9-]+)\.json$/);
  const entries = Array.isArray(pkg?.entries) ? pkg.entries : null;
  if (entries && (pkg.version !== 1 || pkg.sourceLocale !== manifest.defaultLocale ||
      pkg.target !== (root === webRoot ? 'web' : 'rn'))) throw new Error('Pack version, source language or target mismatch');
  const locale = canonicalCode(config.locale ?? (entries ? pkg.locale : name?.[3]));
  if (entries && pkg.locale !== locale) throw new Error('Pack locale mismatch');
  if (locale === manifest.defaultLocale || !manifest.locales.some(entry => entry.code === locale)) {
    throw new Error('Target locale must be registered and differ from the source locale');
  }
  const groups = new Map();
  if (entries) {
    for (const entry of entries) {
      if (config.module && config.module !== entry.module) throw new Error('Pack contains a different module: ' + entry.module);
      if (!groups.has(entry.module)) groups.set(entry.module, []);
      groups.get(entry.module).push(entry);
    }
  } else {
    groups.set(config.module ?? name?.[2], null);
  }
  const modules = modulesIn(root, manifest.defaultLocale);
  let accepted = 0;
  let rejected = 0;
  const outputs = [];
  for (const [module, records] of groups) {
    if (!modules.includes(module)) throw new Error('Unknown module: ' + module);
    const translations = records ? recordsFrom(JSON.stringify({ entries: records }), config.input, root) :
      recordsFrom(raw, config.input, root);
    const source = getSource(root, manifest.defaultLocale, module);
    const path = catalogPath(root, locale, module);
    const hashesPath = hashPath(root, locale, module);
    const targetRaw = liveRead(path);
    const target = root === webRoot ? readFlat(path) :
      Object.fromEntries(flatten(targetRaw === undefined ? {} : parseJson(targetRaw, path)));
    const hashes = readFlat(hashesPath);
    let changed = 0;
    for (const [key, { translation, hash }] of translations) {
      const original = translationSource(source, key, root, locale);
      const digest = typeof original === 'string' ? sourceHash(original) : undefined;
      const problems = digest ? validateTranslation(original, translation, glossary, locale) : { key: '未知源词条' };
      if (records && hash !== digest) problems.stale = '翻译包源文指纹缺失或已过期';
      if (Object.keys(problems).length) {
        rejected++;
        console.error(module + ' ' + key + ': ' + Object.values(problems).flat().join('；'));
        continue;
      }
      target[key] = translation;
      hashes[key] = digest;
      accepted++;
      changed++;
    }
    if (!changed) continue;
    const catalog = root === rnRoot ? expandCatalogs({ [path]: JSON.stringify(target) }) : target;
    const output = config.out ? resolve(config.out, module + '.' + locale + '.json') : join(repo, path);
    outputs.push([output, catalog]);
    if (!config.out) outputs.push([join(repo, hashesPath), hashes]);
  }
  if (!config['dry-run']) {
    for (const [output, content] of outputs) {
      mkdirSync(dirname(output), { recursive: true });
      writeJson(output, content);
    }
  }
  console.log('Import ' + locale + ': ' + accepted + ' accepted, ' + rejected + ' rejected, ' +
    (config['dry-run'] ? 'dry-run' : outputs.length + ' files written'));
  return rejected ? 1 : 0;
}

function addLocale(config, manifest) {
  if (!config.modelName?.trim()) throw new Error('add requires --modelName (English language name)');
  const code = canonicalCode(config.locale);
  if (manifest.locales.some(entry => entry.code === code)) throw new Error('Locale already registered: ' + code);
  const fallback = config.fallback ?? manifest.defaultLocale;
  if (!manifest.locales.some(entry => entry.code === fallback)) throw new Error('Unknown fallback: ' + fallback);
  const language = new Intl.Locale(code).language;
  const name = config.name ?? new Intl.DisplayNames([code], { type: 'language' }).of(code);
  const entry = { code, name, fallback, element: config.element ?? language, nuxt: config.nuxt ?? language,
    intl: config.intl ?? code, status: 'draft', modelName: config.modelName.trim() };
  manifest.locales.push(entry);
  readManifest(() => JSON.stringify(manifest));
  const folder = join(repo, webRoot, code);
  mkdirSync(folder);
  const modules = modulesIn(webRoot, manifest.defaultLocale);
  for (const module of modules) writeJson(join(folder, module + '.json'), {});
  writeJson(manifestFile, manifest);
  console.log('Added ' + code + ' (' + name + ', draft), ' + modules.length + ' empty catalogs');
}

try {
  const { values: config } = parseArgs({ args, options });
  const manifest = readManifest();
  const root = config.rn ? rnRoot : webRoot;
  const extra = config.glossary ? parseJson(readFileSync(config.glossary, 'utf8'), config.glossary) : {};
  const glossary = readGlossary(liveRead, extra);
  let base = config.base;
  if (!base && ['status', 'export'].includes(command) && root === webRoot) {
    try {
      base = execFileSync('git', ['merge-base', 'HEAD', 'origin/main'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
    } catch {
      base = 'HEAD';
    }
  }
  const previous = base ? gitRead(base) : undefined;
  if (command === 'status') {
    if (config.rn) throw new Error('status currently reports Web catalogs; use export --rn for RN gaps');
    const rows = catalogStatus({ manifest, glossary, previous }).filter(row =>
      (!config.locale || row.code === config.locale) && (!config.module || row.module === config.module));
    if (!rows.length) throw new Error('No locale/module matched');
    for (const { issues, ...summary } of rows) console.log(JSON.stringify(summary));
  } else if (command === 'export') {
    const locale = canonicalCode(config.locale);
    if (locale === manifest.defaultLocale || !manifest.locales.some(entry => entry.code === locale)) {
      throw new Error('Target locale must be registered and differ from the source locale');
    }
    exportPack(config, manifest, locale, root, glossary, previous);
  } else if (command === 'import') {
    process.exitCode = importPack(config, manifest, root, glossary);
  } else if (command === 'add') {
    addLocale(config, manifest);
  } else {
    throw new Error('Usage: i18n:{status|export|import|add} -- [--locale TAG] [--module MODULE] [--input FILE]');
  }
} catch (error) {
  console.error(error.message);
  process.exitCode = 2;
}
