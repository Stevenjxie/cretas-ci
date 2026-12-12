import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import sectionSource from '../CostStructureSection.vue?raw';
import zhCN from '@/locales/zh-CN/smartbi.json';
import enUS from '@/locales/en-US/smartbi.json';
import itIT from '@/locales/it-IT/smartbi.json';
import CostStructureSection from '../CostStructureSection.vue';
import { COST_KEYS, toCostStructureView } from '../customerDashboardView';

const zh = zhCN as Record<string, string>;

/** The server block (B692): four totals, material only as a total. */
function block(overrides: Record<string, unknown> = {}) {
  return {
    period: 'year', startDate: '2026-01-01', endDate: '2026-12-12',
    basis: '按所选期间内最新一次上传的财务成本记录汇总',
    materialCost: 5300.5, laborCost: 2000.7, overheadCost: 800.9, totalCost: 8102.1,
    available: true,
    ...overrides,
  };
}

function render(overrides: Record<string, unknown> = {}) {
  const view = toCostStructureView(block(overrides));
  if (!view) throw new Error('no view');
  return mount(CostStructureSection, { props: { cost: view } });
}

describe('customer dashboard cost structure section', () => {
  it('shows the four totals when the reader may see them', () => {
    const wrapper = render();
    expect(wrapper.attributes('data-state')).toBe('value');
    expect(COST_KEYS.map((key) => wrapper.find(`[data-testid="cost-${key}"]`).text())).toEqual([
      `${zh['smartbi.platformDashboard.cost.material']}5,300.5`,
      `${zh['smartbi.platformDashboard.cost.labor']}2,000.7`,
      `${zh['smartbi.platformDashboard.cost.overhead']}800.9`,
      `${zh['smartbi.platformDashboard.cost.total']}8,102.1`,
    ]);
    expect(wrapper.find('[data-testid="cost-basis"]').text()).toContain(zh['smartbi.platformDashboard.cost.materialNote']);
    expect(wrapper.find('[data-testid="cost-hidden"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="cost-unavailable"]').exists()).toBe(false);
  });

  it('says "not shown by permission" when the amounts are hidden, never 0', () => {
    const wrapper = render({
      materialCost: null, laborCost: null, overheadCost: null, totalCost: null,
      amountsHidden: true, hiddenReason: '当前权限下不显示金额。',
    });
    expect(wrapper.attributes('data-state')).toBe('hidden');
    expect(wrapper.find('[data-testid="cost-hidden"]').text()).toBe(zh['smartbi.platformDashboard.cost.hidden']);
    expect(wrapper.find('[data-testid="cost-material"]').exists()).toBe(false);
    expect(wrapper.text()).not.toMatch(/\b0\b/);
  });

  it('hides even if a hidden block still carried a number', () => {
    const wrapper = render({ amountsHidden: true });
    expect(wrapper.attributes('data-state')).toBe('hidden');
    expect(wrapper.text()).not.toContain('5,300.5');
  });

  it('shows the server reason when the data is unavailable, never 0', () => {
    const reason = '所选期间没有上传的成本记录，成本结构无法计算';
    const wrapper = render({
      materialCost: null, laborCost: null, overheadCost: null, totalCost: null,
      available: false, unavailableReason: reason,
    });
    expect(wrapper.attributes('data-state')).toBe('unavailable');
    expect(wrapper.find('[data-testid="cost-unavailable"]').text()).toBe(
      zh['smartbi.platformDashboard.cost.unavailable'].replace('{reason}', reason));
    expect(wrapper.find('[data-testid="cost-total"]').exists()).toBe(false);
    expect(wrapper.text()).not.toMatch(/\b0\b/);
  });

  it('never carries anything but the four totals onto the page', () => {
    const view = toCostStructureView(block({
      materialItems: [{ name: '面粉', unitPrice: 4.37, amount: 3100.13 }], purchasePrice: 4.37,
    }));
    expect(view?.rows.map((row) => row.key)).toEqual(['material', 'labor', 'overhead', 'total']);
    expect(JSON.stringify(view)).not.toMatch(/3100\.13|4\.37|unitPrice|purchasePrice|面粉/);
  });

  it('is absent when the response has no block', () => {
    expect(toCostStructureView(null)).toBeNull();
    expect(toCostStructureView(undefined)).toBeNull();
  });
});

describe('cost structure wording', () => {
  const used = [...new Set([...sectionSource.matchAll(/'(smartbi\.platformDashboard\.[A-Za-z.]+)'/g)].map((match) => match[1]))];
  const dynamic = COST_KEYS.map((key) => `smartbi.platformDashboard.cost.${key}`);

  it('finds the keys the section uses', () => {
    expect(used).toEqual(expect.arrayContaining([
      'smartbi.platformDashboard.section.costStructure',
      'smartbi.platformDashboard.cost.hidden',
      'smartbi.platformDashboard.cost.unavailable',
      'smartbi.platformDashboard.cost.materialNote',
    ]));
  });

  it.each([...used, ...dynamic])('%s exists in Chinese, English and Italian', (key) => {
    const en = (enUS as Record<string, string>)[key];
    const it = (itIT as Record<string, string>)[key];
    expect(zh[key], 'zh-CN').toBeTruthy();
    expect(en, 'en-US').toBeTruthy();
    expect(it, 'it-IT').toBeTruthy();
    expect(en, 'en-US is translated').not.toBe(zh[key]);
    expect(it, 'it-IT is translated').not.toBe(zh[key]);
    expect(/\p{Script=Han}/u.test(en + it), 'no Chinese left in en-US / it-IT').toBe(false);
  });
});
