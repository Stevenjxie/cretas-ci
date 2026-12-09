import ElementPlus from 'element-plus';
import { flushPromises, mount } from '@vue/test-utils';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { WhatIfResponse } from '@/api/smartbi/python-service';
import WhatIfSimulator from '../WhatIfSimulator.vue';

const mocks = vi.hoisted(() => ({
  simulate: vi.fn(),
  setOption: vi.fn(),
  dispose: vi.fn(),
  insightSources: [] as Array<() => unknown>,
  permission: { canViewPrice: true },
}));

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'TEST' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => mocks.permission }));
vi.mock('@/api/smartbi/upload', () => ({
  getUploadHistory: async () => ({ success: true, data: [{ id: 9, fileName: 'fixture.xlsx', sheetName: 'Sheet1' }] }),
}));
vi.mock('@/api/smartbi/python-service', () => ({ simulateWhatIf: mocks.simulate }));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: mocks.setOption, dispose: mocks.dispose, resize: vi.fn() }) },
}));
vi.mock('@/composables/useChartInsight', async () => {
  const { ref } = await import('vue');
  return {
    useChartInsight: (source: () => unknown) => {
      mocks.insightSources.push(source);
      return { insight: ref(null), loading: ref(false) };
    },
  };
});

const visible: WhatIfResponse = {
  success: true,
  amountsHidden: false,
  costStructure: {
    totalRevenue: 1200, totalCost: 700, ingredientRatio: 0.4, laborRatio: 0.3,
    rentRatio: 0.2, otherRatio: 0.1, grossMargin: 5 / 12,
  },
  scenarios: [{
    name: 'custom', priceChangePct: 0, costChangePct: 0, trafficChangePct: 0,
    currentRevenue: 1200, currentCost: 700, currentGrossProfit: 500, currentGrossMargin: 5 / 12,
    projectedRevenue: 1200, projectedCost: 700, projectedGrossProfit: 500, projectedGrossMargin: 5 / 12,
    revenueImpact: 0, revenueImpactPct: 0, grossProfitImpact: 0, grossProfitImpactPct: 0,
    breakevenPriceChangePct: null,
  }],
  sensitivityMatrix: [
    { priceChangePct: 0, costChangePct: 0, grossProfit: 500, grossMargin: 0.4 },
    { priceChangePct: 5, costChangePct: 0, grossProfit: 0, grossMargin: 0 },
  ],
  comparisonChart: { labels: ['基准', '乐观'], revenues: [1200, 1350], costs: [700, 700], profits: [500, 650] },
};

const hidden: WhatIfResponse = {
  success: true,
  amountsHidden: true,
  costStructure: {
    totalRevenue: null, totalCost: null, ingredientRatio: null, laborRatio: null,
    rentRatio: null, otherRatio: null, grossMargin: null,
  },
  scenarios: [{
    name: 'custom', priceChangePct: 0, costChangePct: 0, trafficChangePct: 0,
    currentRevenue: null, currentCost: null, currentGrossProfit: null, currentGrossMargin: null,
    projectedRevenue: null, projectedCost: null, projectedGrossProfit: null, projectedGrossMargin: null,
    revenueImpact: null, revenueImpactPct: null, grossProfitImpact: null, grossProfitImpactPct: null,
    breakevenPriceChangePct: null,
  }],
  sensitivityMatrix: [{ priceChangePct: 0, costChangePct: 0, grossProfit: null, grossMargin: null }],
  comparisonChart: { labels: ['基准', '乐观'], revenues: [null, null], costs: [null, null], profits: [null, null] },
};

async function show(response: WhatIfResponse) {
  mocks.simulate.mockResolvedValue(response);
  const wrapper = mount(WhatIfSimulator, { global: { plugins: [ElementPlus] } });
  await flushPromises();
  return wrapper;
}

function seriesFor(title: string) {
  const options = mocks.setOption.mock.calls.map(([option]) => option);
  return options.find(option => option.title.text === title)?.series;
}

beforeEach(() => {
  vi.clearAllMocks();
  mocks.permission.canViewPrice = true;
  mocks.insightSources.length = 0;
});

describe('WhatIfSimulator 的金额可见性', () => {
  it('有权限时显示金额、正常画图并保留真实的零', async () => {
    const wrapper = await show(visible);
    expect(wrapper.get('.kpi-value').text()).toBe('1200');
    expect(wrapper.text()).not.toContain('按权限不显示');
    expect(seriesFor('价格变动影响分析')?.[0].data[6]).toBe(1200);
    expect(seriesFor('敏感性分析 (毛利率%)')?.[0].data).toEqual([[0, 0, 40], [1, 0, 0]]);
    expect(seriesFor('三种情景对比')?.[0].data).toEqual([1200, 1350]);
    expect(mocks.insightSources.map(source => source())).not.toContain(null);
  });

  it('已显示金额后收到遮盖响应时清除图和已保存方案里的金额，滑块仍可调整', async () => {
    const wrapper = await show(visible);
    const button = (label: string) => wrapper.findAll('button').find(node => node.text() === label)!;
    await button('保存方案').trigger('click');
    mocks.simulate.mockResolvedValue({
      ...hidden,
      comparisonChart: visible.comparisonChart,
    });
    mocks.setOption.mockClear();
    await wrapper.getComponent({ name: 'ElSlider' }).setValue(5);
    await button('运行模拟').trigger('click');
    await flushPromises();

    expect(mocks.simulate.mock.lastCall?.[0].scenarios[0].priceChangePct).toBe(5);
    expect(wrapper.get('.cost-val').text()).toBe('按权限不显示');
    expect(wrapper.get('.kpi-value').text()).toBe('按权限不显示');
    expect(wrapper.get('[role="alert"]').text()).toBe('图表金额按权限不显示');
    expect(wrapper.get('.el-table').text()).not.toContain('1200');
    expect(wrapper.findAll('.chart-container')).toHaveLength(0);
    expect(mocks.setOption).not.toHaveBeenCalled();
    expect(mocks.dispose).toHaveBeenCalledTimes(3);
    expect(mocks.insightSources.map(source => source())).toEqual([null, null]);
  });

  it('所有字段为空且没有遮盖标记时说明原因并跳过全部图表', async () => {
    const wrapper = await show({ ...hidden, amountsHidden: undefined });
    expect(wrapper.get('[role="alert"]').text()).toBe('图表金额按权限不显示');
    expect(wrapper.findAll('.chart-container')).toHaveLength(0);
    expect(mocks.setOption).not.toHaveBeenCalled();
    expect(mocks.insightSources.map(source => source())).toEqual([null, null]);
  });

  it('没有遮盖标记时也跳过各图中的 null，并保留仍可见的数值', async () => {
    const wrapper = await show({
      ...visible,
      amountsHidden: undefined,
      costStructure: { ...visible.costStructure!, totalRevenue: null },
      scenarios: [{ ...visible.scenarios![0], projectedRevenue: null }],
      sensitivityMatrix: [hidden.sensitivityMatrix![0], visible.sensitivityMatrix![1]],
      comparisonChart: { ...visible.comparisonChart!, revenues: [null, 1350], profits: [null, null] },
    });
    expect(seriesFor('价格变动影响分析')?.map((series: { name: string }) => series.name)).toEqual(['成本']);
    expect(seriesFor('敏感性分析 (毛利率%)')?.[0].data).toEqual([[1, 0, 0]]);
    expect(seriesFor('三种情景对比')).toMatchObject([{ name: '收入', data: ['-', 1350] }, { name: '成本' }]);
    expect(wrapper.get('.kpi-value').text()).toBe('按权限不显示');
    expect(mocks.insightSources.map(source => source())).toEqual([null, null]);
  });

  it('前端价格权限关闭时也保留参数控件并遮盖金额', async () => {
    mocks.permission.canViewPrice = false;
    const wrapper = await show(visible);
    expect(wrapper.findAll('[role="slider"]')).toHaveLength(4);
    expect(wrapper.get('.kpi-value').text()).toBe('按权限不显示');
    expect(mocks.setOption).not.toHaveBeenCalled();
  });
});
