import { describe, expect, it } from 'vitest';
import { chartGroup, chartsForModule, featuredCharts, issueValueChart } from '../blacklakeChartGroups';
import type { FixedChart, FixedBiModule } from '../blacklakeFixedBi';

const keys = ['finished-KG', 'products-KG', 'cost-daily', 'cost-product', 'quality-["砍排修油","KG"]', 'stage-["出料","KG"]', 'issues-KG', ...Array.from({ length: 94 }, (_, i) => `quality-${i}`)];
const charts = keys.map(key => ({ key, total: 1 } as FixedChart));
describe('图表分组和页面分流', () => {
  it('默认不超过八张，展开保留全部 101 张且不重复', () => {
    const featured = featuredCharts(charts, 'factory');
    expect(featured.length).toBeLessThanOrEqual(8);
    const expanded = [...featured, ...charts.filter(c => !featured.includes(c))];
    expect(new Set(expanded.map(c => c.key)).size).toBe(101);
    expect(charts.every(c => chartGroup(c.key))).toBe(true);
  });
  it.each<[FixedBiModule, string[]]>([
    ['finance', ['cost']], ['production', ['quality', 'stage']], ['trend', ['finished', 'cost']],
    ['kpi', []], ['indicator', []], ['cost', []],
  ])('%s 只展示指定分组', (module, allowed) => {
    expect(chartsForModule(charts, module).every(c => allowed.includes(chartGroup(c.key)!))).toBe(true);
    if (allowed.length) expect(chartsForModule(charts, module).length).toBeGreaterThan(0);
    else expect(chartsForModule(charts, module)).toHaveLength(0);
  });
  it('报告不超过三张', () => expect(featuredCharts(charts, 'report').length).toBeLessThanOrEqual(3));
  it('趋势仅保留成品、成本和领料的按日图', () => {
    const input = [...charts, { key: 'issues-daily', total: 1 } as FixedChart];
    expect(chartsForModule(input, 'trend').map(chart => chart.key)).toEqual([
      'finished-KG', 'cost-daily', 'issues-daily',
    ]);
  });
  it('领料按日及材料汇总金额，缺金额的行不当作零', () => {
    const rows = [
      { issueDate: '2026-11-01', materialName: 'A', materialCode: 'A', issueCost: 5 },
      { issueDate: '2026-11-01', materialName: 'B', materialCode: 'B', issueCost: null },
      { issueDate: '2026-11-02', materialName: 'A', materialCode: 'A', issueCost: 7 },
    ] as Parameters<typeof issueValueChart>[0];
    expect(issueValueChart(rows, true, '', '')?.points).toEqual([{ label: '2026-11-01', value: 5 }, { label: '2026-11-02', value: 7 }]);
    expect(issueValueChart(rows, false, '', '')?.points).toEqual([{ label: 'A', value: 12 }]);
  });
  it('领料图下分析写出合计、最高项和缺金额条数，不再只重复口径说明', () => {
    const rows = [
      { issueDate: '2026-11-01', materialName: 'A', materialCode: 'A', issueCost: 5 },
      { issueDate: '2026-11-01', materialName: 'B', materialCode: 'B', issueCost: null },
      { issueDate: '2026-11-02', materialName: 'C', materialCode: 'C', issueCost: 9 },
    ] as Parameters<typeof issueValueChart>[0];
    const seen: unknown[] = [];
    const chart = issueValueChart(rows, false, '', '口径', input => { seen.push(input); return 'described'; });
    expect(seen).toEqual([{ total: 14, peak: 'C', highest: 9, missing: 1 }]);
    expect(chart?.finding).toBe('described');
    expect(chart?.basis).toBe('口径');
  });
});
