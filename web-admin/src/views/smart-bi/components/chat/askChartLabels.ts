import { i18n } from '@/i18n';
import { defaultLocale } from '@/i18n/preferences';

const suffixKeys: Record<string, string> = {
  趋势: 'trend', 对比: 'comparison', 占比: 'share', 分布: 'distribution', 排名: 'ranking',
};

export function fitCompactCategoryLabels(
  categories: string[], labelSpace: number, measure: (text: string, fontSize: number) => number,
) {
  const slot = Math.max(20, Math.floor(labelSpace / Math.max(1, Math.min(categories.length, 6))) - 4);
  const interval = Math.max(0, Math.ceil(categories.length / 6) - 1);
  const names = categories.map(category => category.trim().replace(/\s+/gu, ' '));
  const formatterFor = (labels: string[]) => {
    const byName = new Map(categories.map((category, index) => [category, labels[index]]));
    return (value: string) => byName.get(value) ?? value;
  };
  const labelMargin = 12;
  for (const fontSize of [12, 11, 10]) {
    const labels = names.map(name => {
      if (measure(name, fontSize) <= slot) return name;
      const words = name.split(' ');
      for (let i = words.length - 1; i > 0; i--) {
        const first = words.slice(0, i).join(' ');
        const second = words.slice(i).join(' ');
        if (Math.max(measure(first, fontSize), measure(second, fontSize)) <= slot) return first + '\n' + second;
      }
      return '';
    });
    if (labels.every(Boolean)) {
      return { interval, fontSize, rotate: 0, margin: labelMargin, lineHeight: fontSize + 2,
        bottom: labels.some(label => label.includes('\n')) ? 44 : 32,
        formatter: formatterFor(labels) };
    }
  }

  const fontSize = 10;
  const limit = 100;
  const shorten = (name: string) => {
    if (measure(name, fontSize) <= limit) return name;
    const chars = Array.from(name);
    for (let keep = chars.length - 1; keep >= 2; keep--) {
      const sides = Math.floor(keep / 2);
      const label = chars.slice(0, keep - sides).join('') + '…' + chars.slice(-sides).join('');
      if (measure(label, fontSize) <= limit) return label;
    }
    return name;
  };
  const labels = names.map(shorten);
  const longest = Math.max(...labels.map(label => measure(label, fontSize)), 0);
  const rotate = 50;
  return { interval, fontSize, rotate, margin: labelMargin, lineHeight: fontSize + 2,
    bottom: Math.ceil(longest * Math.sin(rotate * Math.PI / 180)) + 32,
    formatter: formatterFor(labels) };
}

/** Translate known chart captions only. Series, dimensions and category values belong to the data. */
export function localizeAskChartTitle(title: string): string {
  if (i18n.global.locale.value === defaultLocale) return title;
  const { t } = i18n.global;
  const grouped = /^按「([^」]+)」汇总「([^」]+)」$/.exec(title);
  if (grouped) return t('common.ask.chartTitle.grouped', { group: grouped[1], metric: grouped[2] });

  if (title === '数据概览') return t('common.ask.chartTitle.overview');
  const derived = /^(.+?)\s*(趋势|对比|占比|分布|排名)(?:分析)?(\s*\([^)]*\))?$/.exec(title);
  if (!derived) return title;
  const key = suffixKeys[derived[2] ?? ''];
  return t(`common.ask.chartTitle.${key}`, { metric: derived[1] }) + (derived[3] ?? '');
}
