import { describe, expect, it, vi } from 'vitest';
import { buildChartInsight, fetchTier2Insight } from '../../chartInsight';
import { chartSignalsFromOption, inferAiChartMeta } from '../aiChartMeta';

const codes = ['A01', 'B01', 'C01'];
// 90 days x 3 products with the recorded F006 per-product production margins.
const rows = Array.from({ length: 90 }, (_, day) => codes.map((code, i) => ({
  code, kg: [132, 113.52, 150.48][i] + (day % 9 - 4), good: 100 - i * 15 + day % 9,
}))).flat();
const result = (labels: string[], series: Array<{ name: string; data: number[] }>, locale?: string,
  chartType = 'bar', yAxis: unknown = { name: 'kg' }) => {
  const option = { xAxis: { data: labels }, yAxis, series };
  const meta = inferAiChartMeta({ chartType, title: 'Production', ...chartSignalsFromOption(option) });
  return buildChartInsight({ chartType, config: option, meta }, { canViewFinance: true }, locale);
};
const totalFor = (key: 'kg' | 'good', code: string) =>
  Number(rows.filter(row => row.code === code).reduce((sum, row) => sum + row[key], 0).toFixed(2));

describe('Ask chart rule insight', () => {
  it.each([
    ['zh-CN', '产量', '38.0%', '1.1'],
    ['en-US', 'Production', '38.0%', '1.1'],
    ['it-IT', 'Produzione', '38,0%', '1,1'],
  ])('explains only the primary metric using source values in %s', (locale, name, share, ratio) => {
    const primary = codes.map(code => totalFor('kg', code));
    const secondary = codes.map(code => totalFor('good', code));
    const total = primary.reduce((sum, value) => sum + value, 0);
    const number = new Intl.NumberFormat(locale, { maximumFractionDigits: 2 });
    const footer = result(codes, [{ name, data: primary }, { name: 'Good units', data: secondary }], locale)!;
    expect(footer).toEqual(result(codes, [{ name, data: primary }], locale));
    expect(footer.finding).toMatch(new RegExp(`^${name}[:：]`));
    expect(footer.finding).toContain('C01');
    expect(footer.finding).toContain(number.format(totalFor('kg', 'C01')));
    expect(footer.finding).toContain('B01');
    expect(footer.finding).toContain(number.format(totalFor('kg', 'B01')));
    expect(footer.finding.match(/kg/g)).toHaveLength(2);
    expect(((totalFor('kg', 'C01') / total) * 100).toFixed(1)).toBe(share.replace(',', '.').slice(0, -1));
    expect((totalFor('kg', 'C01') / (total / codes.length)).toFixed(1)).toBe(ratio.replace(',', '.'));
    expect(footer.finding).toContain(share);
    expect(footer.finding).toContain(ratio);
    const gap = ((total / codes.length - totalFor('kg', 'B01')) / (total / codes.length)) * 100;
    expect(footer.suggestion).toContain(`${new Intl.NumberFormat(locale, {
      minimumFractionDigits: 1, maximumFractionDigits: 1,
    }).format(gap)}%`);
  });

  it.each([
    ['zh-CN', '产量', '产量共50条，最高154.48kg，最低109.52kg。'],
    ['en-US', 'Production', 'Production: 50 records, highest 154.48 kg, lowest 109.52 kg.'],
    ['it-IT', 'Produzione', 'Produzione: 50 rilevazioni, massimo 154,48 kg, minimo 109,52 kg.'],
  ])('describes repeated row labels without ranking products in %s', (locale, metric, text) => {
    const sample = rows.slice(0, 50);
    const detail = result(sample.map(row => row.code), [
      { name: metric, data: sample.map(row => row.kg) },
      { name: '良品数', data: sample.map(row => row.good) },
    ], locale);
    expect(detail?.finding).toBe(text);
    expect(detail?.suggestion).toBeUndefined();
  });

  it.each(['良品率', 'Yield rate', 'Tasso di resa', '平均单价', '均价', 'Unit price', 'Prezzo medio'])(
    'does not sum the non-additive metric %s', name => {
      const series = [{ name, data: [25, 35, 50, 60] }];
      const labels = [...codes, 'D01'];
      const rank = result(labels, series, undefined, 'bar', {})!.finding;
      const trend = result(labels, series, undefined, 'line', {})!.finding;
      expect(rank).toContain('D01');
      expect(rank).not.toMatch(/占合计|前三合计/);
      expect(trend).toMatch(/各期平均.*42\.5/);
      expect(trend).not.toContain('区间合计');
    },
  );

  it('shows a top-three share for unique additive categories', () => {
    const footer = result([...codes, 'D01'], [{ name: '产量', data: [40, 30, 20, 10] }]);
    expect(footer?.finding).toContain('前三合计占90.0%');
  });

  it('uses the value axis associated with the primary series', () => {
    const footer = result(codes, [{ name: '产量', data: [10, 20, 30] }, { name: '良品率', data: [90, 85, 88] }],
      undefined, 'bar', [{ name: 'kg' }, { name: '%' }]);
    expect(footer?.finding).toContain('C01最高，30kg');
    expect(footer?.finding).not.toContain('良品率');
  });

  it('does not send an ambiguous detail chart to the server, and only sends paired primary values for unique categories', async () => {
    const fetchMock = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ success: false })));
    vi.stubGlobal('fetch', fetchMock);
    try {
      const option = {
        xAxis: { data: ['A01', 'A01', 'C01'] },
        series: [{ name: '产量(kg)', data: [10, null, 30] }, { name: '良品数', data: [15, 16, 17] }],
      };
      const meta = inferAiChartMeta({ chartType: 'bar', title: '', ...chartSignalsFromOption(option) });
      const perms = { canViewFinance: true };
      expect(await fetchTier2Insight({ meta, chartType: 'bar', config: option }, perms, 'F006')).toBeNull();
      expect(fetchMock).not.toHaveBeenCalled();
      option.xAxis.data[1] = 'B01';
      await fetchTier2Insight({ meta, chartType: 'bar', config: option }, perms, 'F006');
      expect(fetchMock).toHaveBeenCalledTimes(1);
      expect(JSON.parse(String(fetchMock.mock.calls[0][1]?.body))).toMatchObject({
        series_values: [10, null, 30], series_labels: ['A01', 'B01', 'C01'], aggregation: 'unknown',
      });
      const secondAxis = {
        xAxis: [{ data: ['X', 'Y', 'Z'] }, { data: ['A01', 'B01', 'C01'] }],
        series: [{ ...option.series[0], xAxisIndex: 1 }],
      };
      await fetchTier2Insight({ meta, chartType: 'bar', config: secondAxis }, perms, 'F006');
      expect(JSON.parse(String(fetchMock.mock.calls[1][1]?.body))).toMatchObject({
        series_values: [10, null, 30], series_labels: ['A01', 'B01', 'C01'],
      });
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
