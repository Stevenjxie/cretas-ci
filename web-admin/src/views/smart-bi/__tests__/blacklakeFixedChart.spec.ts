import { mount } from '@vue/test-utils';
import { describe, expect, it, vi } from 'vitest';
import BlacklakeFixedChart from '../BlacklakeFixedChart.vue';

vi.mock('@/utils/echarts', () => ({}));
vi.mock('vue-echarts', () => ({ default: { name: 'VChart', props: ['option'], template: '<div />' } }));

describe('Blacklake fixed chart labels', () => {
  it.each([false, true])('avoids overlapping labels while preserving every point (compact=%s)', (compact) => {
    const points = Array.from({ length: 15 }, (_, i) => ({ label: `2026-11-${String(i + 1).padStart(2, '0')}`, value: i }));
    const wrapper = mount(BlacklakeFixedChart, { props: { compact, chart: {
      key: 'finished-KG', title: 'Output', unit: 'KG', kind: 'line', points,
      basis: 'Source', total: 105, previous: null, finding: 'Output',
    } } });
    const option = wrapper.findComponent({ name: 'VChart' }).props('option') as any;
    expect(option.xAxis.axisLabel.hideOverlap).toBe(true);
    expect(option.xAxis.data).toEqual(points.map(point => point.label));
    expect(option.series[0].data).toEqual(points.map(point => point.value));
    if (compact) expect(option.media.every((item: any) => item.option.xAxis.axisLabel.hideOverlap)).toBe(true);
    expect(wrapper.findAll('tbody tr')).toHaveLength(15);
  });
});
