import manifest from '../locales/locales.json';

export const pseudoLocale = manifest.pseudoLocale;
export const pseudoMarkers = { start: '⟦', end: '⟧' };

// Preserve message syntax and round expansion to the nearest character.
export function pseudoMessage(message: string): string {
  return message.split(/(\s*\|\s*)/).map((variant, index) => {
    if (index % 2) return variant;
    const visible = variant.replace(/\{[^{}]*\}|@(?:\.[\w-]+)?:[\w.-]+/g, '').trim();
    return pseudoMarkers.start + variant + '～'.repeat(Math.round(visible.length * 0.35)) + pseudoMarkers.end;
  }).join('');
}
