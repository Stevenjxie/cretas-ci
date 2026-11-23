import type { Plugin } from 'vite';

const elementModule = 'virtual:cretas-element-locales';
const nuxtModule = 'virtual:cretas-nuxt-locales';
const fallbackModule = 'virtual:cretas-pilot-fallback';

type ManifestEntry = {
  status: string;
  element: string;
  nuxt: string;
};

type LocaleManifest = {
  defaultLocale: string;
  locales: readonly ManifestEntry[];
};

export function localeBundle(manifest: LocaleManifest): Plugin {
  let production: boolean;
  return {
    name: 'cretas-locale-bundle',
    configResolved(config) {
      production = config.isProduction;
    },
    resolveId(id) {
      if (id === elementModule || id === nuxtModule || id === fallbackModule) return '\0' + id;
    },
    load(id) {
      if (id === '\0' + fallbackModule) {
        // Vite needs a literal glob so that only the manifest's default catalog is emitted.
        const pattern = JSON.stringify(`/src/locales/${manifest.defaultLocale}/*.json`);
        return `export const catalogs = import.meta.glob(${pattern}, { eager: true, import: 'default' });`;
      }
      if (id !== '\0' + elementModule && id !== '\0' + nuxtModule) return;
      const active = manifest.locales.filter(entry => entry.status === 'enabled' || (!production && entry.status === 'draft'));
      const element = id === '\0' + elementModule;
      const codes = [...new Set(active.map(entry => element ? entry.element : entry.nuxt))];
      const imports = codes.map((code, index) => element
        ? `import pack${index} from ${JSON.stringify(`element-plus/es/locale/lang/${code}.mjs`)};`
        : `import { ${code} as pack${index} } from '@nuxt/ui/locale';`);
      const entries = codes.map((code, index) => `${JSON.stringify(code)}: pack${index}`);
      return `${imports.join('\n')}\nexport const packs = { ${entries.join(', ')} };`;
    },
  };
}
