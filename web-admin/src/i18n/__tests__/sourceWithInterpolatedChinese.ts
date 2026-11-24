import { sourceWithChinese } from '@/i18n-pilot/sourceForTests';
import { useT } from '@/i18n-pilot/useT';

/** Resolve T2's single-line interpolations for source assertions on Chinese UI copy. */
export function sourceWithInterpolatedChinese(source: string): string {
  const { zh } = useT();
  const interpolations = /\bt\('((?:warehouse|procurement)\.[\w.]+)', \{ (value\d+: [^\r\n]*?) \}\)/g;
  return sourceWithChinese(source.replace(interpolations, (_, key: string, args: string) => {
    const values = Object.fromEntries(
      [...args.matchAll(/(value\d+): (.*?)(?:, (?=value\d+:)|$)/g)].map(([, name, argument]) => {
        const expression = argument.startsWith('String(') ? argument.slice(7, -1) : argument;
        return [name, '${' + expression + '}'];
      }),
    );
    return '`' + zh(key, values).replaceAll('\n', '\\n') + '`';
  }));
}
