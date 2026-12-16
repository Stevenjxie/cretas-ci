/**
 * B531 / B532: negative Blacklake issue price → withheld cost marker, entry alert, bold negatives,
 * product search, customer filter state, row → detail drawer → 问 AI. Fixture uses the real 六膳门 shape
 * (material BCP2026100002 issued at -70.911485, work-order material cost -7091.1485).
 */
import { flushPromises, mount, RouterLinkStub } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it, vi } from 'vitest';
import type { ExternalCostData, ExternalCostMetrics, ExternalWorkOrderCost } from '@/api/smartbi/factoryGold';
import BlacklakeCostAnalysis from '../BlacklakeCostAnalysis.vue';
import { costRowFilter, isNegative, orderAiQuestion } from '../blacklakeCostFilters';
import { askAiKey, type AskAiRequest } from '@/views/smart-bi/chartFocus';
import { costAlertText, costAlerts, fixedBiSnapshot } from '@/views/smart-bi/blacklakeFixedBi';

vi.mock('@/api/smartbi/common', () => ({ pythonFetch: vi.fn().mockResolvedValue({ success: true, data: null }), PYTHON_LLM_TIMEOUT_MS: 1 }));
vi.mock('@/api/request', () => ({ default: { get: vi.fn().mockResolvedValue({ data: [] }) } }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));
vi.mock('@/utils/echarts', () => ({ default: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }) } }));

const metrics: ExternalCostMetrics = {
  totalCost: 520, materialCost: 500, laborCost: 20, costMissingOrders: 0, materialCostMissingOrders: 0, laborCostMissingOrders: 0,
  unitCosts: [], unitCostMissingOrders: 0, inputByUnit: [], issuedMaterialCost: 500, yieldRate: null, yieldComparableOrders: 0,
  workOrderCount: 2, priceMissingCount: 0, valuationIssueCount: 1, overheadMissingCount: 0, costUnreliableOrders: 1,
};
const order = (code: string, product: string, name: string, cost: number | null, extra: Partial<ExternalWorkOrderCost> = {}): ExternalWorkOrderCost => ({
  workOrderCode: code, costDate: '2026-10-29', productCode: product, productName: name, outputUnit: 'KG', outputQty: 40,
  materialCost: cost === null ? null : cost - 20, laborCost: cost === null ? null : 20, totalCost: cost, unitCost: cost === null ? null : cost / 40,
  inputByUnit: [], yieldRate: null, yieldUnavailableReason: null, ...extra,
});
const BAD = order('GD202610290006', 'BCP2026110005', '牛肋条半成品', null, {
  costUnreliable: true, rawTotalCost: -7071.1485, rawMaterialCost: -7091.1485,
  unreliableLines: [{ lineId: 'L-BAD', materialCode: 'BCP2026100002', materialName: '叮咚牛肋条（真空包）', unit: '包', quantity: 100, unitPrice: -70.911485 }],
});
const OK = order('GD202610290007', 'CP2026100001', '红烧牛腩', 520);
const CREDIT = order('GD202610290008', 'CP2026100009', '退料单', -12);
const data: ExternalCostData = {
  sourceSystem: 'blacklake', sourceLabel: '黑湖', costCollectedAt: '2026-11-28T00:01:00Z', issueCollectedAt: '2026-11-28T00:01:00Z',
  stale: false, permissionMessage: null, summary: metrics,
  daily: [{ ...metrics, costDate: '2026-10-29', hasMaterialCredit: false }],
  products: [{ ...metrics, productCode: 'BCP2026110005', productName: '牛肋条半成品', totalCost: null },
    { ...metrics, productCode: 'CP2026100001', productName: '红烧牛腩', costUnreliableOrders: 0 }],
  workOrders: [BAD, OK, CREDIT],
  materialIssues: [
    { lineId: 'L-BAD', issueDate: '2026-10-29', workOrderCode: BAD.workOrderCode, materialCode: 'BCP2026100002', materialName: '叮咚牛肋条（真空包）',
      unit: '包', quantity: 100, effectiveUnitPrice: null, issueCost: null, priceSource: 'invalid_valuation', negativeUnitPrice: -70.911485 },
    { lineId: 'L-OK', issueDate: '2026-10-29', workOrderCode: OK.workOrderCode, materialCode: 'YL01', materialName: '牛腩',
      unit: 'KG', quantity: 50, effectiveUnitPrice: 10, issueCost: 500, priceSource: 'reported', negativeUnitPrice: null },
  ],
  alerts: [{ type: 'negative_unit_price', severity: 'high', lineId: 'L-BAD', issueDate: '2026-10-29', workOrderCode: BAD.workOrderCode,
    materialCode: 'BCP2026100002', materialName: '叮咚牛肋条（真空包）', unit: '包', quantity: 100, unitPrice: -70.911485 }],
};
const overlay = { props: ['modelValue'], template: '<div v-if="modelValue"><slot /></div>' };
function mountPage(askAi?: (request: AskAiRequest) => void) {
  return mount(BlacklakeCostAnalysis, {
    props: { data, factoryId: 'LIUSHANMEN', canViewPrice: true },
    global: { plugins: [ElementPlus], provide: askAi ? { [askAiKey as symbol]: askAi } : {},
      stubs: { RouterLink: RouterLinkStub, BlacklakeCostOverview: true, BlacklakeUnitCostChart: true, BlacklakeChartAnalysis: true,
        ChartInsight: true, ChartInsightProvider: true, teleport: true, 'el-drawer': overlay } },
  });
}
const orderCodes = (page: ReturnType<typeof mountPage>) => page.findAll('[data-testid="blacklake-cost-orders"] .el-table__body tr')
  .map(row => row.findAll('td')[2]?.text().split(' ')[0]);

describe('B531 entry alert + withheld cost', () => {
  it('shows excluded totals only with cost access', async () => {
    const page = mountPage();
    const enriched = { ...data, summary: { ...metrics, excludedTotalCost: -9876.54 } };
    await page.setProps({ data: enriched });
    const note = '[data-testid="excluded-order-total"]';
    expect(page.get(note).text().replace(/,/g, '')).toContain('-9876.54');
    expect(page.get(note).text()).toContain('1');
    await page.setProps({ canViewPrice: false });
    expect(page.find(note).exists()).toBe(false);
    await page.setProps({ canViewPrice: true, data: { ...enriched, permissionMessage: 'denied' } });
    expect(page.find(note).exists()).toBe(false);
    page.unmount();
  });

  it('alert text names the work order, line, material and negative value', () => {
    const [alert] = costAlerts(data);
    const text = costAlertText(alert);
    for (const part of ['GD202610290006', 'L-BAD', '2026-10-29', 'BCP2026100002', '-70.91']) expect(text).toContain(part);
    expect(costAlerts({ ...data, permissionMessage: 'no' })).toEqual([]);
    expect(costAlerts({ ...data, alerts: [] })).toEqual([]);
  });

  it('cost modules carry the alert and the unreliable count as notices; the drill row marks the raw value', () => {
    const { charts, notices } = fixedBiSnapshot('alerts', { production: null, cost: data }, { production: null, cost: null });
    expect(notices.some(item => item.includes('GD202610290006') && item.includes('L-BAD'))).toBe(true);
    expect(notices.some(item => item.includes('1') && /unreliable|不可靠/i.test(item))).toBe(true);
    const daily = charts.find(item => item.key === 'cost-daily');
    const table = daily?.drill?.(daily.points[0]);
    const bad = table?.rows.find(cells => cells[1] === BAD.workOrderCode);
    expect(bad?.[3]).toBe('—');
    expect(bad?.[6]).toContain('-7,071.15');
    expect(table?.rows.find(cells => cells[1] === OK.workOrderCode)?.[6]).toBe('');
    // Negative control: no alerts, no unreliable orders → neither notice.
    const clean = fixedBiSnapshot('alerts', { production: null, cost: { ...data, alerts: [], summary: { ...metrics, costUnreliableOrders: 0 } } },
      { production: null, cost: null });
    expect(clean.notices.some(item => item.includes('L-BAD'))).toBe(false);
  });
});

describe('B532 成本损耗异常 page', () => {
  it('filter helpers', () => {
    const match = costRowFilter(' bcp2026 ');
    expect(match({ productCode: 'BCP2026110005', productName: null })).toBe(true);
    expect(match({ productCode: 'CP1', productName: '红烧牛腩', workOrderCode: 'GD-BCP2026' })).toBe(true);
    expect(match({ productCode: 'CP1', productName: '红烧牛腩' })).toBe(false);
    expect(costRowFilter('')({ productCode: 'x', productName: null })).toBe(true);
    expect([isNegative(-0.01), isNegative(0), isNegative(null), isNegative(3)]).toEqual([true, false, false, false]);
  });

  it('product search narrows work orders; customer filter is visible but disabled with the reason', async () => {
    const page = mountPage();
    await flushPromises();
    expect(orderCodes(page)).toHaveLength(3);
    const search = page.get('[data-testid="blacklake-cost-product-search"]');
    await (search.element.tagName === 'INPUT' ? search : search.get('input')).setValue('红烧');
    await flushPromises();
    expect(orderCodes(page)).toEqual([OK.workOrderCode]);
    expect(page.get('[data-testid="blacklake-cost-filter-count"]').text()).toMatch(/1.*3/);
    expect(page.get('[data-testid="blacklake-cost-customer-filter"]').html()).toMatch(/is-disabled|disabled/);
    expect(page.get('[data-testid="blacklake-cost-filters"]').text()).toMatch(/客户|customer/i);
    page.unmount();
  });

  it('negative costs are bold-black, unreliable orders carry the tag and the raw value', async () => {
    const page = mountPage();
    await flushPromises();
    expect(page.findAll('[data-testid="blacklake-cost-unreliable-tag"]')).toHaveLength(1);
    expect(page.findAll('[data-testid="blacklake-cost-raw-value"]').map(item => item.text()).join(' ')).toContain('-7,071.15');
    const negatives = page.findAll('.cost-negative').map(item => item.text());
    expect(negatives.some(text => text.includes('-12'))).toBe(true);
    expect(page.get('[data-testid="blacklake-issue-negative-price"]').text()).toContain('-70.9115');
    // Negative control: a positive amount is not styled as an anomaly.
    expect(negatives.some(text => text.trim() === '¥520.00' || text.trim() === '520.00')).toBe(false);
    page.unmount();
  });

  it('a row click opens the work-order drawer with its issue lines and asks AI about that order', async () => {
    const askAi = vi.fn<(request: AskAiRequest) => void>();
    const page = mountPage(askAi);
    await flushPromises();
    await page.findAll('[data-testid="blacklake-cost-orders"] .el-table__body tr')[0].trigger('click');
    await flushPromises();
    expect(page.find('[data-testid="blacklake-cost-drawer-unreliable"]').exists()).toBe(true);
    expect(page.findAll('[data-testid="blacklake-cost-drawer-issue"]').map(row => row.text()).join(' ')).toContain('L-BAD');
    await page.get('[data-testid="blacklake-cost-drawer-ask"]').trigger('click');
    expect(askAi).toHaveBeenCalledTimes(1);
    const { question } = askAi.mock.calls[0][0];
    expect(question).toContain(BAD.workOrderCode);
    expect(question).toContain('-70.9115');
    expect(question).toContain('-7071.1485');
    page.unmount();
  });

  it('without a page 问 AI host the drawer has no AI button', async () => {
    const page = mountPage();
    await flushPromises();
    await page.findAll('[data-testid="blacklake-cost-orders"] .el-table__body tr')[1].trigger('click');
    await flushPromises();
    expect(page.find('[data-testid="blacklake-cost-drawer-ask"]').exists()).toBe(false);
    page.unmount();
  });

  it('AI question for a normal order is the ordinary analysis question', () => {
    const t = (key: string, values?: Record<string, string | number>) => `${key}|${JSON.stringify(values ?? {})}`;
    expect(orderAiQuestion(OK, [], t)).toMatch(/^common\.blacklakeCost\.ai\.question\|/);
    expect(orderAiQuestion(BAD, [], t)).toMatch(/^common\.blacklakeCost\.ai\.unreliableQuestion\|/);
  });
});
