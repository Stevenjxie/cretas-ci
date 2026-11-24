import { describe, expect, it } from 'vitest';
import { costTrendInsightChart } from '@/views/production-analytics/costInsightCharts';
import type { CostStructureData } from '@/api/smartbi/factoryGold';
import { buildChartInsight, type ChartWithMeta } from '../../chartInsight';
import { chartSignalsFromOption, inferAiChartMeta } from '../aiChartMeta';

const permissions = { canViewFinance: true };
const dates = ['2026-11-10', '2026-11-11', '2026-11-12'];
const salesMeta = { xDim: 'time', yMetric: 'revenue', aggregation: 'sum', domain: 'factory' } as const;

describe('insight copy parity with main', () => {
  it('keeps all four FactoryCostAnalysis cost components and their peak-date advice', () => {
    const rows = dates.map((statDate, index) => {
      const multiplier = [1, 2, 9][index];
      return {
        statDate, factoryId: 'F006', productTypeId: null, batchCount: 1,
        totalPlannedQty: null, totalActualQty: null, totalGoodQty: null, avgYieldRate: null,
        totalMaterialCost: 300 * multiplier, totalLaborCost: 100 * multiplier,
        totalEquipmentCost: 25 * multiplier, totalOtherCost: 5 * multiplier, totalCost: 430 * multiplier,
        version: 1, updatedAt: null,
      };
    });
    const current: CostStructureData = { rows, summary: {
      totalMaterialCost: 3600, totalLaborCost: 1200, totalEquipmentCost: 300, totalOtherCost: 60,
      totalCost: 5160, batchCount: 3, totalActualQty: null,
    } };
    const chart = costTrendInsightChart(current, null)!;
    expect(buildChartInsight(chart, permissions)).toMatchInlineSnapshot(`
      {
        "finding": "区间合计¥5,160；11-12最高，¥3,870，是平均的2.3倍；其中材料占69.8%；后半段比前半段高800.0%。",
        "source": "rules",
        "suggestion": "先查11-12：比平均高125.0%，对照其他日期的材料，核对峰值来自哪些记录。",
        "tier": 1,
      }
    `);
  });

  it('keeps the SalesAnalysis dynamic sales trend from its single revenue dataset', () => {
    const chart: ChartWithMeta = {
      chartType: 'line', meta: salesMeta,
      config: { xAxis: { data: dates }, series: [{ name: '销售额', type: 'line', data: [200, 400, 1600] }] },
    };
    expect(buildChartInsight(chart, permissions)).toMatchInlineSnapshot(`
      {
        "finding": "区间合计¥2,200；2026-11-12最高，¥1,600，是平均的2.2倍；后半段比前半段高700.0%。",
        "source": "rules",
        "suggestion": "先查2026-11-12：比平均高118.2%，对照其他日期的明细，核对峰值来自哪些记录。",
        "tier": 1,
      }
    `);
  });

  it('keeps the Ask revenue stack after the message renderer projects its series', () => {
    const option = {
      xAxis: { type: 'category', data: ['华东', '华南', '华北'] },
      yAxis: { type: 'value', name: '元' },
      series: [
        { name: '堂食', type: 'bar', stack: 'revenue', data: [150, 400, 650] },
        { name: '外卖', type: 'bar', stack: 'revenue', data: [600, 50, 250] },
      ],
    };
    const title = '收入分布';
    const meta = inferAiChartMeta({ title, chartType: 'bar', ...chartSignalsFromOption(option) });
    const projected = option.series.map(({ name, type, data }) => ({ name, type, data }));
    expect(buildChartInsight({ chartType: 'bar', title, meta,
      config: { xAxis: option.xAxis, series: projected } }, permissions)).toMatchInlineSnapshot(`
        {
          "finding": "华北最高，¥900，是平均的1.3倍，占合计42.9%；最低是华南，¥450。",
          "source": "rules",
          "suggestion": "先看华南：比平均低35.7%，找出差在哪里。",
          "tier": 1,
        }
      `);
  });

  it('keeps duplicate categories on a non-Ask dashboard in its existing analysis', () => {
    const config = { xAxis: { data: ['A', 'A', 'B'] }, series: [{ type: 'bar', data: [20, 40, 5] }] };
    const chart: ChartWithMeta = { chartType: 'bar', config, meta: { ...salesMeta, xDim: 'category' } };
    expect(buildChartInsight(chart, permissions)).toMatchInlineSnapshot(`
      {
        "finding": "A最高，¥40，是平均的1.8倍，占合计61.5%；最低是B，¥5。",
        "source": "rules",
        "suggestion": "先看B：比平均低76.9%，找出差在哪里。",
        "tier": 1,
      }
    `);
  });
});
