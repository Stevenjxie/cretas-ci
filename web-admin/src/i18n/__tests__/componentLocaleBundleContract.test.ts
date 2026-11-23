// @vitest-environment node
import { resolve } from 'node:path';
import { build } from 'vite';
import { afterAll, beforeAll, expect, it, vi } from 'vitest';
import { localeBundle } from '../../../scripts/i18n/localeBundle';
import manifest from '../../locales/locales.json';

// The shared Vitest setup clears storage even for Node-only tests.
beforeAll(() => { vi.stubGlobal('localStorage', { clear() {} }); });
afterAll(() => { vi.unstubAllGlobals(); });

it('emits only manifest locale packs for both component libraries', async () => {
  const result = await build({
    configFile: false,
    logLevel: 'silent',
    plugins: [localeBundle(manifest)],
    resolve: { alias: { '@': resolve('src') } },
    build: {
      write: false,
      minify: false,
      lib: {
        entry: {
          element: resolve('src/i18n/elementLocale.ts'),
          nuxt: resolve('src/plugins/nuxtUiLocaleSource.mjs'),
          pilot: resolve('src/i18n-pilot/useT.ts'),
        },
        formats: ['es'],
      },
      rollupOptions: { external: ['vue', 'vue-i18n'] },
    },
  });

  const bundles = Array.isArray(result) ? result : [result];
  const chunks = bundles.flatMap(bundle => {
    if (!('output' in bundle)) throw new Error('Expected a Vite bundle');
    return bundle.output.filter(chunk => chunk.type === 'chunk');
  });
  const renderedModules = (bundleChunks: typeof chunks) => bundleChunks.flatMap(chunk =>
    Object.entries(chunk.modules).filter(([, info]) => info.renderedLength > 0).map(([id]) => id),
  );
  const packs = (ids: string[], pattern: RegExp) => [...new Set(ids.flatMap(id => {
    const match = pattern.exec(id);
    return match ? [match[1]] : [];
  }))].sort();
  const active = manifest.locales.filter(entry => entry.status === 'enabled' || entry.status === 'draft');
  const modules = renderedModules(chunks);
  expect(packs(modules, /\/element-plus\/es\/locale\/lang\/([^/]+)\.mjs$/))
    .toEqual([...new Set(active.map(entry => entry.element))].sort());
  expect(packs(modules, /\/@nuxt\/ui\/dist\/runtime\/locale\/(?!index\.js$)([^/]+)\.js$/))
    .toEqual([...new Set(active.map(entry => entry.nuxt))].sort());

  const byFile = new Map(chunks.map(chunk => [chunk.fileName, chunk]));
  const pilot = chunks.find(chunk => chunk.isEntry && chunk.name === 'pilot');
  if (!pilot) throw new Error('Expected the pilot entry chunk');
  const pilotImports = new Set<typeof pilot>();
  function visit(chunk: typeof pilot) {
    if (pilotImports.has(chunk)) return;
    pilotImports.add(chunk);
    for (const file of chunk.imports) {
      const dependency = byFile.get(file);
      if (dependency) visit(dependency);
    }
  }
  visit(pilot);
  // Shared and lazy vue-i18n catalogs use ?raw. The synchronous pilot
  // fallback must contain the default locale's actual parsed catalogs only.
  expect(packs(renderedModules([...pilotImports]), /\/src\/locales\/([^/]+)\/[^/]+\.json$/))
    .toEqual([manifest.defaultLocale]);
});
