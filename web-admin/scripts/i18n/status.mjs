import { catalogPath, hashPath, liveRead, modulesIn, readFlat, readGlossary, readManifest, sourceHash,
  validateTranslation, webRoot } from './catalogs.mjs';

export const metrics = ['missing', 'stale', 'empty', 'placeholder', 'sourceText', 'terminology'];

// Keep the existing absolute limits for the shipped partial catalogs. The
// per-key check below prevents these limits from permitting any new defect.
const enabledPartialCatalogs = new Set(['en-US', 'it-IT']);
const missingLimits = { procurement: 208, production: 614, quality: 142, sales: 470, warehouse: 434 };

function integrityLimit({ code, module }, metric) {
  if (!enabledPartialCatalogs.has(code)) return 0;
  if (metric === 'missing') return missingLimits[module] ?? 0;
  return metric === 'sourceText' && module === 'common' ? 1 : 0;
}

export function catalogStatus({ manifest = readManifest(), read = liveRead, previous, modules,
  glossary = readGlossary(read) } = {}) {
  const rows = [];
  const sourceModules = modules ?? modulesIn(webRoot, manifest.defaultLocale, read);
  for (const { code, status } of manifest.locales) {
    if (code === manifest.defaultLocale) continue;
    for (const module of sourceModules) {
      const sourcePath = catalogPath(webRoot, manifest.defaultLocale, module);
      const targetPath = catalogPath(webRoot, code, module);
      const hashesPath = hashPath(webRoot, code, module);
      const source = readFlat(sourcePath, read);
      const target = readFlat(targetPath, read);
      const hashes = readFlat(hashesPath, read);
      const oldSource = previous ? readFlat(sourcePath, previous) : {};
      const oldTarget = previous ? readFlat(targetPath, previous) : {};
      const counts = Object.fromEntries(metrics.map(type => [type, 0]));
      const issues = {};
      for (const [key, original] of Object.entries(source)) {
        const value = target[key];
        const reasons = value === undefined ? { missing: '缺译文' } : validateTranslation(original, value, glossary, code);
        if (value !== undefined) {
          const fingerprint = key.match(/_([a-f0-9]{12})$/)?.[1];
          const digest = sourceHash(original);
          const saved = hashes[key];
          if ((saved !== undefined && saved !== digest) || (fingerprint && fingerprint !== digest.slice(0, 12)) ||
              (saved === undefined && Object.hasOwn(oldSource, key) && oldSource[key] !== original && value === oldTarget[key])) {
            reasons.stale = '中文原文已变更';
          }
        }
        if (!Object.keys(reasons).length) continue;
        issues[key] = reasons;
        for (const [type, reason] of Object.entries(reasons)) {
          counts[type] += type === 'terminology' ? reason.length : 1;
        }
      }
      rows.push({ code, status, module, sourceCount: Object.keys(source).length, counts, issues });
    }
  }
  return rows;
}

export function gateCatalogs(rows, baseRows) {
  const previous = new Map(baseRows.map(row => [row.code + '/' + row.module, row]));
  const failures = [];
  for (const row of rows) {
    if (row.status !== 'enabled') continue;
    const base = previous.get(row.code + '/' + row.module);
    for (const metric of metrics) {
      const baseCount = base?.counts[metric] ?? 0;
      const allowed = metric === 'terminology' ? baseCount : Math.min(integrityLimit(row, metric), baseCount);
      if (row.counts[metric] > allowed) {
        failures.push(row.code + '/' + row.module + ' ' + metric + ': ' + row.counts[metric] + ' > ' + allowed);
      }
    }
    // Compare keys in memory only. Fixing one legacy defect cannot hide a new one.
    const oldIssues = base?.issues ?? {};
    for (const [key, reasons] of Object.entries(row.issues)) {
      for (const [metric, reason] of Object.entries(reasons)) {
        if (metric !== 'terminology' && !oldIssues[key]?.[metric]) {
          failures.push(row.code + '/' + row.module + ' ' + key + ': ' + reason);
        }
      }
    }
  }
  return failures;
}
