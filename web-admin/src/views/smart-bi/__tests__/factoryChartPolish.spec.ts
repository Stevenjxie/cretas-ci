import { describe, expect, it } from 'vitest';
import { MAX_LABEL_WIDTH_SHARE, polishFactoryChartOption, shortProductLabel } from '../factoryChartPolish';

const names = ['Ravioli verdure sfuso (散装菜肉饺子 4kg)', '鲜肉水饺 500g', 'Pizza margherita（玛格丽特披萨）'];
const barOption = () => ({
  xAxis: { type: 'value' },
  yAxis: { type: 'category', data: names },
  series: [{ type: 'bar', data: [300, 200, 100] }],
  grid: { left: '15%', containLabel: true },
});

describe('shortProductLabel', () => {
  it('uses the Chinese name inside the last bracket and falls back to the full label', () => {
    expect(shortProductLabel(names[0])).toBe('散装菜肉饺子 4kg');
    expect(shortProductLabel(names[2])).toBe('玛格丽特披萨');
    expect(shortProductLabel(names[1])).toBe(names[1]);
    expect(shortProductLabel('Pizza (large)')).toBe('Pizza (large)');
  });
});

describe('polishFactoryChartOption', () => {
  it('draws horizontal bars largest-first at the top with value labels and a label column under 35% of the width', () => {
    const input = barOption();
    const out = polishFactoryChartOption(input, 600) as {
      yAxis: { inverse: boolean; data: string[]; axisLabel: { width: number; overflow: string; formatter: (v: string) => string } };
      series: Array<{ label: { show: boolean; position: string } }>;
    };
    expect(out.yAxis.inverse).toBe(true);
    expect(out.yAxis.data).toEqual(names); // data untouched: tooltip and drill-down keep full names
    expect(out.yAxis.axisLabel.width).toBeLessThanOrEqual(600 * MAX_LABEL_WIDTH_SHARE);
    expect(out.yAxis.axisLabel.overflow).toBe('truncate');
    expect(out.yAxis.axisLabel.formatter(names[0])).toBe('散装菜肉饺子 4kg');
    expect(out.series[0].label).toMatchObject({ show: true, position: 'right' });
    expect(input.yAxis).not.toHaveProperty('inverse'); // input is not mutated
  });

  it('turns smoothing off and keeps gaps open for line series', () => {
    const out = polishFactoryChartOption({
      xAxis: { type: 'category', data: ['10-01', '10-02', '10-03'] }, yAxis: { type: 'value' },
      series: [{ type: 'line', smooth: true, connectNulls: true, data: [1, null, 3] }],
    }, 600) as { series: Array<{ smooth: boolean; connectNulls: boolean }> };
    expect(out.series[0].smooth).toBe(false);
    expect(out.series[0].connectNulls).toBe(false);
  });

  it('leaves vertical bar charts alone', () => {
    const input = { xAxis: { type: 'category', data: ['a', 'b'] }, yAxis: { type: 'value' }, series: [{ type: 'bar', data: [1, 2] }] };
    const out = polishFactoryChartOption(input, 600) as typeof input;
    expect(out.xAxis).toEqual(input.xAxis);
    expect(out.yAxis).toEqual(input.yAxis);
  });
});
