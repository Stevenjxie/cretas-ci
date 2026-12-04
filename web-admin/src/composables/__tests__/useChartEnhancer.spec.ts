import { describe, expect, it } from 'vitest';
import { enhanceChartDefaults } from '../useChartEnhancer';

describe('enhanceChartDefaults peak and valley labels', () => {
  it.each([
    ['line', [1500, 1702.6, 1422.46, 1600], [
      { coord: [1, 1702.6], value: 1702.6, text: '1,702.60' },
      { coord: [2, 1422.46], value: 1422.46, text: '1,422.46' },
    ]],
    ['bar', [2000, 12345678, 1422.46, 1800], [
      { coord: [1, 12345678], value: 12345678, text: '1234.57万' },
      { coord: [2, 1422.46], value: 1422.46, text: '1,422.46' },
    ]],
  ] as const)('renders complete, unconstrained labels for %s extrema', (type, data, extrema) => {
    const series: Record<string, unknown> = { type, data: [...data] };
    enhanceChartDefaults({
      xAxis: { type: 'category', data: ['Mon', 'Tue', 'Wed', 'Thu'] },
      yAxis: { type: 'value' },
      series: [series],
    });

    expect(series.markPoint).toMatchObject({
      data: extrema.map(({ coord, value, text }) => ({
        coord,
        value,
        symbol: 'circle',
        label: {
          formatter: text,
          position: 'top',
          backgroundColor: expect.any(String),
          padding: expect.any(Array),
        },
      })),
    });
    const { data: points } = series.markPoint as { data: Array<{ label: Record<string, unknown> }> };
    for (const { label } of points) {
      expect(label.width).toBeUndefined();
      expect(label.overflow).toBeUndefined();
    }
  });
});
