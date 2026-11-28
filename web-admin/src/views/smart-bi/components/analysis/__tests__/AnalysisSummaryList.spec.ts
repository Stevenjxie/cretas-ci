import { mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it } from 'vitest';
import AnalysisSummaryList from '../AnalysisSummaryList.vue';
import { dedupeSummaryItems, summaryKey } from '../analysisSummary';
const overlayStub = { props: ['modelValue'], template: '<div v-if="modelValue" class="el-dialog-stub"><slot /></div>' };

describe('综合分析 items (B530)', () => {
  it('drops repeats that differ only in markdown / punctuation and keeps the longer of two nested items', () => {
    expect(summaryKey('**成本** 上升。')).toBe(summaryKey('成本上升'));
    expect(dedupeSummaryItems([
      '成本上升', '**成本上升**。', '成本上升 12%，主要是牛腩', '出成率正常', '', null, '  ',
    ])).toEqual(['成本上升 12%，主要是牛腩', '出成率正常']);
    // A shorter repeat that arrives after the longer item is dropped too.
    expect(dedupeSummaryItems(['毛利率 18%，环比下降 2 个点', '**毛利率 18%**', '出成率正常'])).toEqual(['毛利率 18%，环比下降 2 个点', '出成率正常']);
    // Negative control: distinct points stay, in first-seen order.
    expect(dedupeSummaryItems(['A 下降', 'B 上升', 'C 持平'])).toEqual(['A 下降', 'B 上升', 'C 持平']);
  });

  const items = ['**一** 要点', '二', '三', '四', '五', '六', '七', '| a | b |\n|---|---|\n| 1 | 2 |'];

  it('shows the top 5 without a collapse toggle and the rest under 查看全部', async () => {
    const wrapper = mount(AnalysisSummaryList, { props: { items }, global: { plugins: [ElementPlus], stubs: { teleport: true, 'el-dialog': overlayStub } } });
    const top = wrapper.findAll('[data-testid="analysis-summary-item"]');
    expect(top).toHaveLength(5);
    expect(top[0].html()).toContain('<strong>一</strong>');
    expect(wrapper.text()).not.toMatch(/展开|收起/);
    const all = wrapper.get('[data-testid="analysis-summary-all"]');
    expect(all.text()).toContain('8');
    await all.trigger('click');
    const dialogItems = wrapper.findAll('[data-testid="analysis-summary-dialog-item"]');
    expect(dialogItems).toHaveLength(8);
    expect(dialogItems[7].find('table').exists()).toBe(true);
    expect(dialogItems[7].findAll('td').map(td => td.text())).toEqual(['1', '2']);
  });

  it('has no 查看全部 when there are 5 or fewer unique items (negative control)', () => {
    const wrapper = mount(AnalysisSummaryList, { props: { items: ['一', '二', '二'] }, global: { plugins: [ElementPlus] } });
    expect(wrapper.findAll('[data-testid="analysis-summary-item"]')).toHaveLength(2);
    expect(wrapper.find('[data-testid="analysis-summary-all"]').exists()).toBe(false);
  });

  it('sanitises model text before rendering', () => {
    const wrapper = mount(AnalysisSummaryList, { props: { items: ['<img src=x onerror="alert(1)">ok'] }, global: { plugins: [ElementPlus] } });
    expect(wrapper.html()).not.toContain('onerror');
  });
});
