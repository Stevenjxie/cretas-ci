import { gitRead, liveRead, readGlossary, readManifest, webRoot } from './catalogs.mjs';
import { changedLiteralPaths, gateLocaleLiterals, sourceRoot } from './locale-literals.mjs';
import { catalogStatus, gateCatalogs } from './status.mjs';

export function checkI18n(base, head) {
  const previous = gitRead(base, sourceRoot);
  const read = head === '--working-tree' ? liveRead : gitRead(head, sourceRoot);
  const manifest = readManifest(read);
  const baseManifest = previous(webRoot + '/locales.json') === undefined ? manifest : readManifest(previous);
  // Score the two catalog snapshots with the same vocabulary, including any
  // variants introduced by this change.
  const glossary = readGlossary(read);
  const rows = catalogStatus({ manifest, read, previous, glossary });
  const baseRows = catalogStatus({ manifest: baseManifest, read: previous, glossary });
  const codes = [...new Set([...manifest.locales, ...baseManifest.locales].map(entry => entry.code))];
  const paths = changedLiteralPaths(base, head);
  const literals = gateLocaleLiterals(paths, read, previous, codes);
  const failures = [...gateCatalogs(rows, baseRows), ...literals.failures];
  for (const row of rows.filter(row => row.status === 'draft')) {
    console.log('Draft ' + row.code + '/' + row.module + ': ' + JSON.stringify(row.counts));
  }
  for (const failure of failures) console.error(failure);
  console.log('i18n: checked ' + rows.length + ' locale/module pairs and ' + literals.occurrences +
    ' locale literal occurrences in ' + paths.length + ' changed files; ' + failures.length + ' violations.');
  return failures.length > 0;
}
