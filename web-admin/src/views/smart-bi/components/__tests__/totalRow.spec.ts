import { expect, it, vi } from 'vitest';
import { mount } from '@vue/test-utils';
import ChartInsightProvider from '../ChartInsightProvider.vue';
import KPIStripPanel from '../../analysis/KPIStripPanel.vue';
import { chartFactRequest } from '../chartInsight';
import { getSmartKPIs } from '@/api/smartbi/analysis';
import { setExplicitLocale } from '@/i18n/preferences';

vi.mock('@/composables/useChartInsight', async () => {
  const { ref } = await import('vue');
  return { useChartInsight: () => ({ insight: ref(null), loading: ref(false), unavailableReason: ref(null) }) };
});

it('shows the total warning only on affected charts and cards', async () => {
  setExplicitLocale('zh-CN');
  const chart = { chartType: 'bar', config: { possibleTotalRow: true } };
  const view = mount(ChartInsightProvider, { props: { chart, perms: { canViewFinance: true } } });
  const note = '表里可能有合计行，未剔除，合计数可能偏大。';
  expect(view.text()).toContain(note);
  const request = chartFactRequest({
    ...chart, meta: { xDim: 'store', yMetric: 'quantity', aggregation: 'sum', domain: 'factory' },
    config: { ...chart.config, xAxis: { data: ['A', 'B'] }, series: [{ data: [30, 31] }] },
  }, { canViewFinance: true }, 'TEST');
  expect(request?.possible_total_row).toBe(true);
  await view.setProps({ chart: { ...chart, config: {} } });
  expect(view.text()).not.toContain(note);
  const kpis = getSmartKPIs({
    rowCount: 5, columnCount: 2,
    columns: [{ name: 'Volume', type: 'int64', sum: 61, possibleTotalRow: true },
      { name: 'Weight', type: 'int64', sum: 12 }],
  });
  expect(kpis).toHaveLength(2);
  const strip = mount(KPIStripPanel, { props: { enriching: false, kpis } });
  expect(strip.text().split(note)).toHaveLength(2);
});
