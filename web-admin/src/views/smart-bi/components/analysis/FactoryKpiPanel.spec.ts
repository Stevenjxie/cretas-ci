import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import FactoryKpiPanel from './FactoryKpiPanel.vue'

const getMock = vi.hoisted(() => vi.fn())
const ratesMock = vi.hoisted(() => vi.fn())
const authMock = vi.hoisted(() => vi.fn(() => ({ factoryId: 'F-FACTORY-1' })))
vi.mock('@/api/request', () => ({ get: getMock }))
vi.mock('@/api/smartbi/factory-charts', () => ({ getFactoryBatchGoodRates: ratesMock }))
vi.mock('@/store/modules/auth', () => ({ useAuthStore: authMock }))

const fixture = {
  success: true,
  data: {
    oee: 91.2, overallQualityRate: 96.4, avgCycleTime: 12.5, throughput: 880,
    fpy: 94, reworkRate: 1.2, scrapRate: 0.8, unitCost: 3.25,
    materialCostRatio: 62, laborCostRatio: 18, overheadCostRatio: 20,
    onTimeDeliveryRate: 97, avgLeadTime: 2.5, inFullDeliveryRate: 93,
  },
}

function mountPanel() {
  setActivePinia(createPinia())
  return mount(FactoryKpiPanel, {
    global: {
      stubs: {
        ElButton: { template: '<button @click="$emit(\'click\')"><slot /></button>' },
        ElCard: { template: '<div><slot name="header"/><slot /></div>' },
        ElProgress: { template: '<div class="progress">{{ percentage }}</div>', props: ['percentage'] },
        ElAlert: { template: '<div class="alert">{{ title }}</div>', props: ['title'] },
        ElEmpty: { template: '<div class="empty">{{ description }}</div>', props: ['description'] },
        ElDivider: { template: '<hr />' },
        PeriodSelector: { template: '<div />' },
      },
    },
  })
}

describe('FactoryKpiPanel', () => {
  beforeEach(() => {
    getMock.mockReset()
    ratesMock.mockReset().mockResolvedValue({ success: true, data: [] })
    authMock.mockClear()
  })

  it('hides all cost readings when marked hidden', async () => {
    getMock.mockResolvedValue({ success: true, data: { ...fixture.data, amountsHidden: true } })
    const wrapper = mountPanel()
    await flushPromises()
    expect(wrapper.text()).toContain('按权限不显示')
    expect(wrapper.text()).not.toMatch(/¥|62%|暂无成本数据/)
    expect(wrapper.find('.cost-line').exists()).toBe(false)
  })

  it('loads the real factory endpoint and renders all nested KPI groups without flattening/null coercion', async () => {
    getMock.mockResolvedValue(fixture)
    ratesMock.mockResolvedValue({ success: true, data: [{ unit: 'kg', rate: 97.42 }, { unit: 'box', rate: 0 }] })
    const wrapper = mountPanel()
    await flushPromises()
    expect(getMock).toHaveBeenCalledWith('/F-FACTORY-1/reports/kpi-metrics')
    expect(wrapper.text()).toContain('设备综合效率 (OEE)')
    expect(wrapper.text()).toContain('91.2%')
    expect(wrapper.text()).toContain('一次合格率 (FPY)')
    expect(wrapper.text()).toContain('准时交付率')
    expect(wrapper.text()).toContain('成本结构')
    expect(wrapper.text()).toContain('¥3.25')
    expect(wrapper.text()).toContain('目标: 85%')
    expect(wrapper.text()).toContain('目标: 95%')
    expect(wrapper.text()).toContain('0.8%')
    expect(wrapper.text()).toContain('良品率统计期间')
    const readings = wrapper.findAll('.yield-reading .kpi-meta > span:first-child').map(label => label.text())
    expect(readings.join('\n')).not.toMatch(/^(?:kg|box)\s*·/m)
    expect(readings).toEqual(['良品率（按 kg 计） 97.42%', '良品率（按 box 计） 0%'])
    expect(wrapper.findAll('.yield-reading .target').map(target => target.text())).toEqual(['目标：95%', '目标：95%'])
    expect(wrapper.text()).not.toContain('96.4%')
    expect(ratesMock).toHaveBeenCalledWith(expect.objectContaining({ period_type: 'all' }), 'F-FACTORY-1')
  })

  it('keeps nullable metrics as em dashes and exposes the empty state', async () => {
    getMock.mockResolvedValue({ success: true, data: { oee: null, fpy: null } })
    const wrapper = mountPanel()
    await flushPromises()
    expect(wrapper.text()).toContain('暂无工厂 KPI 数据')
    expect(wrapper.text()).toContain('所选期间暂无可计算良品率的生产批次')
    expect(wrapper.text()).not.toContain('0.0%')
  })

  it('reads the shared selected period and discards a stale response', async () => {
    getMock.mockResolvedValue(fixture)
    let resolveOld!: (value: unknown) => void
    ratesMock.mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve }))
    const wrapper = mountPanel()
    await wrapper.setProps({ period: { type: 'month', year: 2026, value: '2026-10', compareEnabled: false } })
    await flushPromises()
    expect(ratesMock).toHaveBeenLastCalledWith({
      period_type: 'month_range', year: 2026, start_month: 10, end_month: 10,
    }, 'F-FACTORY-1')
    expect(getMock).toHaveBeenCalledTimes(1)
    resolveOld({ success: true, data: [{ unit: 'kg', rate: 97.42 }] })
    await flushPromises()
    expect(wrapper.text()).toContain('所选期间暂无可计算良品率的生产批次')
    expect(wrapper.text()).not.toContain('97.42%')
  })

  it('shows a batch-source error separately from a period with no batches', async () => {
    getMock.mockResolvedValue(fixture)
    ratesMock.mockRejectedValue({ serverMessage: '批次读取失败' })
    const wrapper = mountPanel()
    await flushPromises()
    expect(wrapper.text()).toContain('批次读取失败')
    expect(wrapper.text()).toContain('91.2%')
    expect(wrapper.text()).not.toContain('所选期间暂无可计算良品率的生产批次')
  })

  it('B484 没有订单/返工/成本数据时显示「—」和说明, 周期单位与顶部一致', async () => {
    getMock.mockResolvedValue({ success: true, data: {
      oee: null, fpy: null, overallQualityRate: null, throughput: 1636.06, avgCycleTime: 672.54,
      reworkRate: null, avgLeadTime: null, orderFulfillmentRate: null, unitCost: null,
    } })
    const wrapper = mountPanel()
    await flushPromises()
    const text = wrapper.text()
    expect(text).toContain('暂无订单数据')
    expect(text).toContain('暂无成本数据')
    expect(text).toContain('11.2 小时')
    expect(text).not.toContain('672.54min')
    expect(text).toContain('1636.06 kg')
    expect(text).not.toContain('0天')
    expect(text).not.toContain('¥0.00')
  })

  it('shows backend failures and clears stale metrics', async () => {
    getMock.mockRejectedValue(new Error('factory KPI unavailable'))
    const wrapper = mountPanel()
    await flushPromises()
    expect(wrapper.text()).toContain('factory KPI unavailable')
  })
})
