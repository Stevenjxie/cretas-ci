import { describe, expect, it } from 'vitest';
import {
  BAR_TOP_N, formatBarValue, MAX_LABEL_WIDTH_SHARE, OTHER_BAR_FLAG, polishFactoryChartOption, shortProductLabel,
} from '../factoryChartPolish';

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

// B484: 「产品产量」31 个产品全挤在一起、标签重叠、数值带 3322.2200000000007。
describe('产品很多的横向条形图: Top 10 + 其他', () => {
  const many = Array.from({ length: 31 }, (_, i) => ({ name: `产品${i + 1}`, qty: (31 - i) * 100.1 + 0.2200000000007 }));
  const manyOption = (name = '产品产量（kg）') => ({
    xAxis: { type: 'value', name }, yAxis: { type: 'category', data: many.map(p => p.name) },
    series: [{ type: 'bar', name, data: many.map(p => p.qty) }],
  });
  type Out = {
    yAxis: { data: string[] };
    xAxis: { axisLabel: { formatter: (v: number) => string } };
    series: Array<{ data: Array<number | { value: number; [k: string]: unknown }>; label: { formatter: (p: { value: number }) => string } }>;
  };

  it('31 个产品 => 10 个产品 + 一根「其他 21 个产品」合计条, 总量不丢', () => {
    const input = manyOption();
    const out = polishFactoryChartOption(input, 600) as unknown as Out;
    expect(out.yAxis.data).toHaveLength(BAR_TOP_N + 1);
    expect(out.yAxis.data.slice(0, BAR_TOP_N)).toEqual(many.slice(0, BAR_TOP_N).map(p => p.name));
    expect(out.yAxis.data.at(-1)).toBe('其他 21 个产品');
    const data = out.series[0].data;
    const other = data.at(-1) as { value: number; [k: string]: unknown };
    expect(other[OTHER_BAR_FLAG]).toBe(true);
    const total = many.reduce((s, p) => s + p.qty, 0);
    const shown = data.reduce<number>((s, d) => s + (typeof d === 'number' ? d : d.value), 0);
    expect(Math.abs(shown - total)).toBeLessThan(0.1);
    // 输入不被改动
    expect(input.yAxis.data).toHaveLength(31);
  });

  it('数值没有浮点尾巴: 千分位、最多 2 位小数', () => {
    const out = polishFactoryChartOption(manyOption(), 600) as unknown as Out;
    for (const d of out.series[0].data) {
      const v = typeof d === 'number' ? d : d.value;
      expect(String(v)).not.toMatch(/\.\d{3,}/);
    }
    expect(formatBarValue(3322.2200000000007)).toBe('3,322.22');
    expect(out.series[0].label.formatter({ value: 3322.2200000000007 })).toBe('3,322.22');
    expect(out.xAxis.axisLabel.formatter(12345.678)).toBe('12,345.68');
  });

  it('阴性对照: 产品不多(<=11)时不合并; 比率图(不良率 %)即使很多也不把比率相加', () => {
    const few = polishFactoryChartOption({
      xAxis: { type: 'value' }, yAxis: { type: 'category', data: many.slice(0, 11).map(p => p.name) },
      series: [{ type: 'bar', name: '产品产量（kg）', data: many.slice(0, 11).map(p => p.qty) }],
    }, 600) as unknown as Out;
    expect(few.yAxis.data).toHaveLength(11);
    const ratio = polishFactoryChartOption(manyOption('不良率排名（%）'), 600) as unknown as Out;
    expect(ratio.yAxis.data).toHaveLength(31);
    expect(ratio.series[0].data).toHaveLength(31);
  });
});

