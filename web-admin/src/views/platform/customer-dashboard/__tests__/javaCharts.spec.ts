import { describe, expect, it } from 'vitest';
import type { CustomerDashboardChart } from '@/api/platformCustomerDashboard';
import { buildCustomerDashboardView, toChartView } from '../customerDashboardView';

interface JavaChartCase {
  key: string;
  chart: CustomerDashboardChart;
  beforeSeries: string[];
  afterLabel?: string;
  afterSeries?: string[];
}

// The dashboard reads the Java charts map, with Jackson's xaxisField/yaxisField spelling.
const charts: JavaChartCase[] = [
  {
    key: 'sales_trend',
    chart: { chartType: 'LINE', xaxisField: 'date', yaxisField: 'amount', data: [{ date: '2026-12-01', amount: 120 }] },
    beforeSeries: ['amount'],
  },
  {
    key: 'category_distribution',
    chart: { chartType: 'PIE', xaxisField: 'category', yaxisField: 'amount', data: [{ category: '产品甲', amount: 80 }] },
    beforeSeries: ['amount'],
  },
  {
    key: '销售趋势',
    chart: {
      chartType: 'LINE', xaxisField: 'date', yaxisField: 'amount',
      data: [{ date: '2026-12-01', amount: 90, quantity: 3 }],
    },
    beforeSeries: ['amount', 'quantity'],
  },
  {
    key: '产品分布',
    chart: { chartType: 'PIE', xaxisField: 'category', yaxisField: 'amount', data: [{ category: '产品乙', amount: 70 }] },
    beforeSeries: ['amount'],
  },
  {
    key: 'department_trend',
    chart: {
      chartType: 'LINE', xaxisField: 'period', yaxisField: 'amount', seriesField: 'department',
      data: [{ period: '2026-W49', 华北部: 12, 华南部: 34 }],
    },
    beforeSeries: ['华北部', '华南部'],
  },
  {
    key: '利润趋势分析',
    chart: {
      chartType: 'LINE_BAR', xaxisField: 'period', yaxisField: 'grossProfit', seriesField: 'metric',
      data: [{ period: '2026-12', revenue: 120, cost: 75, grossProfit: 45, netProfit: null, grossMargin: 37.5 }],
    },
    beforeSeries: ['revenue', 'cost', 'grossProfit', 'netProfit', 'grossMargin'],
  },
  {
    key: '应收账款账龄分布',
    chart: {
      chartType: 'BAR', xaxisField: 'agingBucket', yaxisField: 'amount',
      data: [{ agingBucket: '0-30天', amount: 60, percentage: 25, alertLevel: 'GREEN' }],
    },
    beforeSeries: ['amount', 'percentage'],
  },
  {
    key: '库龄分布',
    chart: { chartType: 'BAR', xaxisField: 'aging', yaxisField: 'value', data: [{ aging: '0-30天', value: 50 }] },
    beforeSeries: ['value'],
  },
  {
    key: '临期风险分布',
    chart: { chartType: 'PIE', xaxisField: 'status', yaxisField: 'value', data: [{ status: '紧急（<7天）', value: 35 }] },
    beforeSeries: ['value'],
  },
  {
    key: '材料类别库存占比',
    chart: { chartType: 'PIE', xaxisField: 'category', yaxisField: 'value', data: [{ category: 'MAT-1', value: 28 }] },
    beforeSeries: ['value'],
  },
  {
    key: '成本结构分析',
    chart: {
      chartType: 'PIE', xaxisField: 'category', yaxisField: 'value',
      data: [{ category: '制造费用', value: 800.9, percentage: 9.88 }],
    },
    beforeSeries: ['value'],
    afterLabel: '制造费用',
    afterSeries: ['value'],
  },
];

describe('Java platform customer dashboard charts', () => {
  it.each(charts)('pins the previous and current label and value fields for $key', ({
    key, chart, beforeSeries, afterLabel, afterSeries = beforeSeries,
  }) => {
    const row = chart.data![0];
    const before = toChartView(key, { ...chart, xaxisField: undefined, yaxisField: undefined });
    const after = toChartView(key, chart);
    expect(before?.labels).toEqual(['']);
    expect(after?.labels).toEqual([afterLabel ?? '']);
    const expectedSeries = (fields: string[]) => fields.map((field) => ({
      name: field === 'value' && fields.length === 1 ? key : field,
      values: [row[field]],
    }));
    expect(before?.series).toEqual(expectedSeries(beforeSeries));
    expect(after?.series).toEqual(expectedSeries(afterSeries));
  });

  it('omits the Java procurement charts carried by the API response', () => {
    const payload = {
      procurement: { charts: {
        采购趋势: { chartType: 'LINE', xaxisField: 'date', yaxisField: 'amount', data: [{ date: '2026-12-01', amount: 60 }] },
        供应商采购占比: { chartType: 'PIE', xaxisField: 'supplier', yaxisField: 'amount', data: [{ supplier: '供应商甲', amount: 60 }] },
        材料类别采购金额: { chartType: 'BAR', xaxisField: 'category', yaxisField: 'amount', data: [{ category: 'MAT-1', amount: 60 }] },
      } },
    };
    expect(buildCustomerDashboardView({ ...payload, sales: { charts: { sales_trend: charts[0].chart } } })
      .sections.flatMap((section) => section.charts.map((chart) => chart.key))).toEqual(['sales_trend']);
  });
});
