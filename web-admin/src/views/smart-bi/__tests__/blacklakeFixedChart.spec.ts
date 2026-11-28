import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it, vi } from 'vitest';
import BlacklakeFixedChart from '../BlacklakeFixedChart.vue';
import { askAiKey, type AskAiRequest } from '../chartFocus';
import type { FixedChart } from '../blacklakeFixedBi';
const overlayStub = { props: ['modelValue'], template: '<div v-if="modelValue" class="el-drawer-stub"><slot /></div>' };

vi.mock('@/utils/echarts', () => ({}));
vi.mock('vue-echarts', () => ({ default: { name: 'VChart', props: ['option'], emits: ['click', 'datazoom'], template: '<div />' } }));

const day = (i: number) => `2026-11-${String(i + 1).padStart(2, '0')}`;
const chartOf = (length: number, extra: Partial<FixedChart> = {}): FixedChart => ({
  key: 'cost-daily', title: 'Cost', unit: 'CNY', kind: 'line',
  points: Array.from({ length }, (_, i) => ({ label: day(i), value: i * 10, key: day(i) })),
  basis: 'Source', total: 0, previous: null, finding: 'Cost', ...extra,
});
const verifyRows = (wrapper: ReturnType<typeof mount>) => wrapper.findAll('[data-testid="blacklake-chart-verify-row"]')
  .map(row => row.find('td').text());

describe('Blacklake fixed chart labels', () => {
  it.each([false, true])('avoids overlapping labels while preserving every point (compact=%s)', (compact) => {
    const points = Array.from({ length: 15 }, (_, i) => ({ label: day(i), value: i }));
    const wrapper = mount(BlacklakeFixedChart, { props: { compact, chart: {
      key: 'finished-KG', title: 'Output', unit: 'KG', kind: 'line', points,
      basis: 'Source', total: 105, previous: null, finding: 'Output',
    } } });
    const option = wrapper.findComponent({ name: 'VChart' }).props('option') as any;
    expect(option.xAxis.axisLabel.hideOverlap).toBe(true);
    expect(option.xAxis.data).toEqual(points.map(point => point.label));
    expect(option.series[0].data).toEqual(points.map(point => point.value));
    if (compact) expect(option.media.every((item: any) => item.option.xAxis.axisLabel.hideOverlap)).toBe(true);
    // B529: 「核对数据」 follows the initial dataZoom window (first 10 of 15), not every day.
    expect(verifyRows(wrapper)).toEqual(points.slice(0, 10).map(point => point.label));
  });
});

describe('B529 chart drill-down', () => {
  it('lists every point when the chart has no zoom window (negative control)', () => {
    const wrapper = mount(BlacklakeFixedChart, { props: { chart: chartOf(5) } });
    expect(verifyRows(wrapper)).toHaveLength(5);
  });

  it('verify table follows a dataZoom event', async () => {
    const wrapper = mount(BlacklakeFixedChart, { props: { chart: chartOf(20) } });
    wrapper.findComponent({ name: 'VChart' }).vm.$emit('datazoom', { batch: [{ startValue: 12, endValue: 14 }] });
    await flushPromises();
    expect(verifyRows(wrapper)).toEqual([day(12), day(13), day(14)]);
    expect(wrapper.get('[data-testid="blacklake-chart-verify-title"]').text()).toContain('3');
  });

  it('a click focuses one point: verify table shows only it, drawer lists its rows, AI gets the focus', async () => {
    const askAi = vi.fn<(request: AskAiRequest) => void>();
    const drill = vi.fn((point: { key?: string }) => ({ columns: ['Order', 'Total'], rows: [[`WO-${point.key}`, '30']] }));
    const wrapper = mount(BlacklakeFixedChart, {
      props: { chart: chartOf(4, { drill }) },
      global: { plugins: [ElementPlus], provide: { [askAiKey as symbol]: askAi }, stubs: { teleport: true, 'el-drawer': overlayStub } },
    });
    wrapper.findComponent({ name: 'VChart' }).vm.$emit('click', { componentType: 'series', name: day(2) });
    await flushPromises();
    expect(verifyRows(wrapper)).toEqual([day(2)]);
    const option = wrapper.findComponent({ name: 'VChart' }).props('option') as any;
    expect(option.series[0].data[2]).toMatchObject({ value: 20 });
    expect(option.series[0].data[1]).toBe(10);
    expect(drill).toHaveBeenCalledWith(expect.objectContaining({ key: day(2) }));
    expect(wrapper.findAll('[data-testid="blacklake-chart-drill-row"]').map(row => row.text())).toEqual([`WO-${day(2)}30`]);
    await wrapper.get('[data-testid="blacklake-chart-drill-ask"]').trigger('click');
    expect(askAi).toHaveBeenCalledTimes(1);
    const request = askAi.mock.calls[0][0];
    expect(request.focus).toMatchObject({ chartKey: 'cost-daily', label: day(2), value: 20, evidence: `Order=WO-${day(2)}，Total=30` });
    expect(request.question).toContain(day(2));

    await wrapper.get('[data-testid="blacklake-chart-clear-focus"]').trigger('click');
    expect(verifyRows(wrapper)).toHaveLength(4);
  });

  it('shows no AI button without a page-level 问 AI host (no duplicate chat UI)', async () => {
    const wrapper = mount(BlacklakeFixedChart, {
      props: { chart: chartOf(3) }, global: { plugins: [ElementPlus], stubs: { teleport: true, 'el-drawer': overlayStub } },
    });
    wrapper.findComponent({ name: 'VChart' }).vm.$emit('click', { componentType: 'series', name: day(1) });
    await flushPromises();
    expect(wrapper.find('[data-testid="blacklake-chart-drill-ask"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="blacklake-chart-drill-empty"]').exists()).toBe(true);
  });

  it('ignores clicks on labels that are not points', async () => {
    const wrapper = mount(BlacklakeFixedChart, { props: { chart: chartOf(3) } });
    wrapper.findComponent({ name: 'VChart' }).vm.$emit('click', { componentType: 'series', name: 'nope' });
    await flushPromises();
    expect(verifyRows(wrapper)).toHaveLength(3);
  });
});
