import { readFileSync } from 'node:fs';

// These API labels are flat UTF-8 entries. Use the actual backend bundle as the response fixture.
export function interfaceCatalog(locale: string): Record<string, string> {
  const file = '../backend/java/cretas-api/src/main/resources/i18n/interface_' + locale + '.properties';
  return Object.fromEntries(readFileSync(file, 'utf8').split(/\r?\n/).filter(line => line.includes('='))
    .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]));
}
