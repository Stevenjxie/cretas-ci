import { expect, it } from 'vitest';
import * as common from '../common';
import { getSmartKPIs } from '../analysis';

function card(extra: Partial<common.ColumnSummary>) {
  return getSmartKPIs({ rowCount: 5, columnCount: 1, columns: [
    { name: '计划品项达成率', type: 'float64', ...extra },
  ] })[0];
}

it('shows a computed ratio with two decimals', () => {
  expect(card({ aggStrategy: 'ratio', ratio: 55 / 75 })).toMatchObject({ value: '73.33', unit: '%', precision: 2 });
});

it('shows a reason even for an all-null column and never shows stale sums', () => {
  expect(card({ type: 'object', aggStrategy: 'ratio', ratio: null, ratioReason: '分母均为零' }).value)
    .toMatch(/无法计算.*分母均为零/);
  expect(card({ sum: 2.98 }).value).toContain('无法计算');
});

it('requires unambiguous visible plan counts and respects server decisions', () => {
  const planned = { name: '原表计划品项数', type: 'int64', sum: 8 };
  const made = { name: '已产出计划品项数', type: 'int64', sum: 3 };
  function value(counts: common.ColumnSummary[], extra: Partial<common.ColumnSummary> = {}) {
    const columns = [{ name: '计划品项达成率', type: 'float64', sum: 2.98, ...extra }, ...counts];
    return getSmartKPIs({ rowCount: 5, columnCount: columns.length, columns })
      .find(c => c.title === '计划品项达成率')?.value;
  }
  expect(value([planned, made])).toBe('37.50');
  expect(value([planned, { ...made, sum: 0 }])).toBe('0.00');
  expect(value([planned, made], { ratio: .25 })).toBe('25.00');
  expect(value([planned, made], { ratio: null, ratioReason: '无有效行' })).toContain('无有效行');
  expect(value([planned, made, made])).toContain('无法计算');
  expect(value([{ ...planned, sum: 0 }, made])).toContain('无法计算');
  expect(value([planned, { ...made, masked: true }])).toContain('无法计算');
  expect(value([planned, { ...made, nullCount: 1 }])).toContain('无法计算');
  expect(value([planned, { ...made, aggStrategy: 'mean' }])).toContain('无法计算');
});

it('keeps readable source labels even when standard names are unique', () => {
  const fields = [['计划外生产品项数', 'product'], ['备注', 'achievement_rate'], ['实产良品kg', 'actual_amount']];
  const map = common.buildDisplayNameMap(fields.map(([originalName, standardName]) =>
    ({ originalName, standardName } as common.FieldDefinition)));
  for (const [name] of fields) expect(map[name]).toBe(name);
});

it('formats fractional bar labels and tooltips without changing counts or missing values', () => {
  const rate = { type: 'bar', name: '计划品项达成率', label: { show: true }, data: [.6875, null, .8125] };
  const count = { type: 'bar', name: '计划外生产品项数', data: [3, 0, 2] };
  common.formatRateSeries([rate, count]);
  const formatted = rate as unknown as { label: { formatter(p: { value: number }): string },
    tooltip: { valueFormatter(v: number | null): string } };
  expect(formatted.label.formatter({ value: .6875 })).toBe('68.75%');
  expect(formatted.tooltip.valueFormatter(.6875)).toBe('68.75%');
  expect(formatted.tooltip.valueFormatter(null)).not.toContain('0%');
  expect(count).not.toHaveProperty('tooltip');
});
