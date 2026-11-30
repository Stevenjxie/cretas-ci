import { describe, expect, it } from 'vitest';
import { i18n } from '@/i18n';
import { buildChartInsight, type ChartMeta, type ChartWithMeta } from '../chartInsight';

const perms = { canViewFinance: true };
const meta: ChartMeta = { xDim: 'product', yMetric: 'quantity', aggregation: 'sum', domain: 'factory', unit: '盒' };
const chart: ChartWithMeta = { chartType: 'bar', meta, config: { series: [{ data: [2, 1] }] } };

describe('localized rule insight formatting', () => {
  it.each([
    ['zh-CN', 'C01最高，1.35万kg，是平均的1.1倍，占合计38.0%；最低是B01，1.02万kg。'],
    ['en-US', 'C01 led at 13,543 kg, or 1.1 times the average, accounting for 38.0% of the total; B01 was lowest at 10,217 kg.'],
    ['it-IT', 'C01 è al primo posto con 13.543 kg, pari a 1,1 volte la media, pari al 38,0% del totale; B01 ha il valore più basso, pari a 10.217 kg.'],
  ])('shows the leading share for three ranked items in %s', (locale, finding) => {
    const result = buildChartInsight({
      ...chart, meta: { ...meta, unit: 'kg' }, config: {
        xAxis: { data: ['A01', 'B01', 'C01'] }, series: [{ data: [11880, 10216.8, 13543.2] }],
      },
    }, perms, locale)!;
    expect(result.finding).toBe(finding);
  });

  it.each([
    ['zh-CN', '前三合计占90.0%'],
    ['en-US', 'the top three accounting for 90.0% of the total'],
    ['it-IT', 'le prime tre voci pari al 90,0% del totale'],
  ])('shows the top-three share for four ranked items in %s', (locale, share) => {
    const result = buildChartInsight({
      ...chart, config: { xAxis: { data: ['A', 'B', 'C', 'D'] }, series: [{ data: [40, 30, 20, 10] }] },
    }, perms, locale)!;
    expect(result.finding).toContain(share);
  });

  it.each([
    ['en-US', 13543.2, '13,543', '135,432,000'],
    ['en-US', 99999.6, '100,000', '999,996,000'],
    ['en-US', 123456.78, '123,457', '1,234,567,800'],
    ['en-US', -123456.5, '-123,457', '-1,234,565,000'],
    ['it-IT', 13543.2, '13.543', '135.432.000'],
    ['it-IT', 99999.6, '100.000', '999.996.000'],
    ['it-IT', 123456.78, '123.457', '1.234.567.800'],
    ['it-IT', -123456.5, '-123.457', '-1.234.565.000'],
  ])('rounds raw quantities and amounts to whole units in %s (%s)', (locale, value, number, yuan) => {
    const trend: ChartWithMeta = {
      chartType: 'line',
      meta: { ...meta, xDim: 'time', aggregation: 'avg', unit: 'kg' },
      config: { series: [{ data: [value, value, value] }] },
    };
    const english = locale === 'en-US';
    const money = english ? `CN¥${number}` : `${number} CN¥`;
    const scaled = `${yuan} CNY`;
    const flatFinding = (amount: string) => english
      ? `All 3 dates were around ${amount}, with a spread below 2%.`
      : `Tutte le 3 date si attestano intorno a ${amount}, con uno scarto inferiore a 2%.`;

    expect(buildChartInsight(trend, perms, locale)!.finding).toBe(flatFinding(`${number} kg`));
    expect(buildChartInsight({
      ...trend, meta: { ...trend.meta!, yMetric: 'revenue', unit: '元' },
    }, perms, locale)!.finding).toBe(flatFinding(money));
    expect(buildChartInsight({
      ...trend, meta: { ...trend.meta!, yMetric: 'revenue', unit: '万元' },
    }, perms, locale)!.finding).toBe(flatFinding(scaled));
    for (const [unit, amount] of [['kg', `${number} kg`], ['元', money]]) {
      expect(buildChartInsight({
        ...chart, chartType: 'sankey',
        flow: { kind: 'chain', stages: [{ label: 'Start', value, unit, display: 'legacy display' }] },
      }, perms, locale)!.finding).toBe(`Start: ${amount}.`);
    }
  });

  it.each([['en-US', '12,346 CNY'], ['it-IT', '12.346 CNY']])('rounds converted CNY in %s', (locale, expected) => {
    const trend: ChartWithMeta = {
      chartType: 'line', meta: { ...meta, xDim: 'time', yMetric: 'revenue', aggregation: 'avg', unit: '万元' },
      config: { series: [{ data: [1.23456, 1.23456, 1.23456] }] },
    };
    expect(buildChartInsight(trend, perms, locale)!.finding).toContain(expected);
  });

  it('keeps the Chinese flow display and scaled currency precision byte-for-byte', () => {
    const value = 13543.2;
    expect(buildChartInsight({
      ...chart, chartType: 'sankey',
      flow: { kind: 'chain', stages: [{ label: 'A', value, unit: 'kg', display: '13,543.20kg' }] },
    }, perms, 'zh-CN')!.finding).toBe('A13,543.20kg。');
    expect(buildChartInsight({
      ...chart, chartType: 'sankey', flow: { kind: 'chain', stages: [{ label: 'A', value, unit: 'kg' }] },
    }, perms, 'zh-CN')!.finding).toBe('A13,543.2kg。');
    expect(buildChartInsight({
      ...chart, chartType: 'line', meta: { ...meta, xDim: 'time', yMetric: 'revenue', aggregation: 'avg', unit: '万元' },
      config: { series: [{ data: [value, value, value] }] },
    }, perms, 'zh-CN')!.finding).toBe('3个日期都在13,543.20 万元左右，最高最低相差不到2%。');
  });

  it.each([
    ['en-US', 'Item 1', '2 boxes', '1 box'],
    ['it-IT', 'Voce 1', '2 scatole', '1 scatola'],
  ])('localizes item labels and counted units in %s', (locale, top, plural, singular) => {
    const result = buildChartInsight(chart, perms, locale)!;
    expect(result.finding).toContain(top);
    expect(result.finding).toContain(plural);
    expect(result.finding).toContain(singular);
    expect(result.finding + result.suggestion).not.toMatch(/\p{Script=Han}/u);
  });

  it.each([
    ['en-US', 'Nov 24, 2026', '0.5 percentage points', '1 date was excluded', '2 dates were excluded'],
    ['it-IT', '24 nov 2026', '0,5 punti percentuali', '1 data esclusa', '2 date escluse'],
  ])('localizes dates, percentage points, and singular/plural date gaps in %s', (locale, date, delta, one, many) => {
    const trend: ChartWithMeta = {
      chartType: 'line',
      meta: { ...meta, xDim: 'time', yMetric: 'pct', aggregation: 'avg' },
      config: {
        xAxis: { data: ['2026-11-24', '2026-11-25', '2026-11-26', '2026-11-27', '2026-11-28'] },
        series: [{ data: [79.5, 80, 80.5, null] }],
      },
    };
    // A named axis category without a usable value contributes to the gap count.
    const first = buildChartInsight({
      ...trend, config: { ...trend.config, xAxis: { data: trend.config.xAxis?.data?.slice(0, 4) } },
    }, perms, locale)!;
    expect(first.finding).toContain(date);
    expect(first.finding).toContain(delta);
    expect(first.finding).toContain(one);
    expect(buildChartInsight(trend, perms, locale)!.finding).toContain(many);
    expect(first.finding + first.suggestion).not.toMatch(/[\p{Script=Han}{}]|%%/u);
  });

  it.each(['en-US', 'it-IT'])('keeps source product names and localizes the remaining chart families in %s', locale => {
    const samples: ChartWithMeta[] = [
      { ...chart, chartType: 'comparison', config: { series: [{ data: [2] }, { data: [1] }] } },
      { ...chart, chartType: 'kpi', config: { series: [{ data: [1] }, { data: [2] }] } },
      { ...chart, chartType: 'pie', config: { series: [{ data: [{ name: '清鸡汤', value: 2 }, 1] }] } },
      { ...chart, chartType: 'funnel', flow: { kind: 'funnel', stages: [
        { label: 'Start', value: 2, unit: '盒', display: '2盒' }, { label: 'Finish', value: 1, unit: '盒' },
      ] } },
    ];
    for (const sample of samples) {
      const result = buildChartInsight(sample, perms, locale)!;
      expect(result.finding).toMatch(/\d+[.,]\d+%/);
      expect((result.finding + result.suggestion).replaceAll('清鸡汤', '')).not.toMatch(/[\p{Script=Han}{}]|%%/u);
    }
    expect(buildChartInsight(samples[2], perms, locale)!.finding).toContain('清鸡汤');
  });

  it('uses the existing Chinese fallback when a rule translation is missing', () => {
    const en = i18n.global.getLocaleMessage('en-US');
    try {
      i18n.global.setLocaleMessage('en-US', {});
      expect(buildChartInsight(chart, perms, 'en-US')!.finding).toContain('项目1最高');
    } finally {
      i18n.global.setLocaleMessage('en-US', en);
    }
  });
});
