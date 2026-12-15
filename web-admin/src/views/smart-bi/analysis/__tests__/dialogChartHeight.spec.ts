import { mount } from '@vue/test-utils';
import { compileStyle, parse } from '@vue/compiler-sfc';
import { afterEach, expect, it } from 'vitest';
import CrossSheetDialog from '../CrossSheetDialog.vue';
import crossSource from '../CrossSheetDialog.vue?raw';
import DrillDownDrawer from '../DrillDownDrawer.vue';
import drillSource from '../DrillDownDrawer.vue?raw';

const props = {
  visible: true, loading: false,
  formatAnalysis: String, getColumnLabel: String,
};
const global = {
  renderStubDefaultSlot: true,
  stubs: { ElDialog: true, ElDrawer: true, ElIcon: true, ElEmpty: true, ElTable: true,
    ElTableColumn: true, ElTag: true, ElBreadcrumb: true, ElBreadcrumbItem: true, ElButton: true,
    ElDescriptions: true, ElDescriptionsItem: true },
};

// Vitest strips component CSS. Compile it with the scope actually mounted by Vue.
const style = document.createElement('style');
function applyStyles(source: string, element: Element) {
  const id = element.getAttributeNames().find(name => name.startsWith('data-v-'));
  style.textContent = parse(source).descriptor.styles.map(block => {
    const result = compileStyle({
      filename: 'dialog.vue', source: block.content, id: id ?? 'data-v-missing', scoped: block.scoped,
    });
    expect(result.errors).toEqual([]);
    return result.code;
  }).join('\n');
  document.head.append(style);
}

afterEach(() => style.remove());

it('sizes both cross-sheet chart targets inside the dialog', () => {
  const charts = ['bar', 'radar'].map(chartType => ({ chartType, title: chartType, config: {} }));
  const wrapper = mount(CrossSheetDialog, {
    global, props: { ...props, result: { success: true, charts }, kpiKeys: [], cleanDisplayLabel: String },
  });
  applyStyles(crossSource, wrapper.get('#cross-chart-0').element);
  for (const id of ['#cross-chart-0', '#cross-chart-1']) {
    expect(getComputedStyle(wrapper.get(id).element).height).toBe('350px');
  }
  wrapper.unmount();
});

it('sizes the drill-down chart target inside the drawer', () => {
  const wrapper = mount(DrillDownDrawer, {
    global, props: { ...props, result: { success: true, chartConfig: {} }, context: {}, stack: [] },
  });
  const chart = wrapper.get('#drill-down-chart').element;
  applyStyles(drillSource, chart);
  expect(getComputedStyle(chart).height).toBe('300px');
  wrapper.unmount();
});
