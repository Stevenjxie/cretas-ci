import { createApp, h, ref } from 'vue';
import { createPinia } from 'pinia';
import { createRouter, createWebHistory, RouterView } from 'vue-router';
import ElementPlus, { ElConfigProvider } from 'element-plus';
import NuxtUI from '@nuxt/ui/vue-plugin';
import * as icons from '@element-plus/icons-vue';
import 'element-plus/dist/index.css';
import '../../src/styles/nuxt-ui.css';
import '../../src/styles/tokens.css';
import '../../src/style.css';
import AIQuery from '../../src/views/smart-bi/AIQuery.vue';
import AiEntryDrawer from '../../src/components/ai-entry/AiEntryDrawer.vue';
import type { AiEntryConfig } from '../../src/components/ai-entry/types';
import DigitalEmployeeConversation from '../../src/components/workdesk/DigitalEmployeeConversation.vue';
import { i18n } from '../../src/i18n';
import { elementLocale } from '../../src/i18n/elementLocale';
import { setExplicitLocale } from '../../src/i18n/preferences';
import AIReports from '../../src/views/analytics/ai-reports/index.vue';
import { useAuthStore } from '../../src/store/modules/auth';
import { usePermissionStore } from '../../src/store/modules/permission';
import { registerEChartsTheme } from '../../src/utils/echarts-theme';
import echarts from '../../src/utils/echarts';

const fixture = window as Window & {
  fixtureAnswer?: string;
  chartLabelBoxes?: (labels: string[]) => Array<{ label: string; corners: number[][] }>;
  chartCategoryLabelLines?: () => string[][];
  chartRenderedSeries?: () => unknown;
  structuredChartLayout?: () => { plotHeight: number; rotation: number; titleVisible: boolean };
};
fixture.chartRenderedSeries = () => {
  const container = document.querySelector<HTMLElement>('.message-chart .chart-container');
  return container && echarts.getInstanceByDom(container)?.getOption()?.series;
};
fixture.structuredChartLayout = () => {
  const container = document.querySelector<HTMLElement>('.structured-chart .chart-container')!;
  const chart = echarts.getInstanceByDom(container)!;
  const options = chart.getOption() as {
    title: Array<{ show: boolean }>;
    xAxis: Array<{ axisLabel: { rotate: number } }>;
  };
  const grid = chart.getModel().getComponent('grid') as unknown as { coordinateSystem: { getRect: () => { height: number } } };
  return { plotHeight: grid.coordinateSystem.getRect().height, rotation: options.xAxis[0]!.axisLabel.rotate,
    titleVisible: options.title[0]!.show };
};
function chartDisplayItems() {
  const container = document.querySelector<HTMLElement>('.message-chart .chart-container');
  const chart = container && echarts.getInstanceByDom(container);
  return (chart ? chart.getZr().storage.getDisplayList() : []).flatMap(item => {
    const { style } = item as typeof item & { style?: { text?: string; opacity?: number } };
    return item.invisible || item.ignore || style?.opacity === 0 || !style?.text ? [] : [{ item, text: style.text }];
  });
}
fixture.chartCategoryLabelLines = () => {
  type AxisNode = { anid?: string; parent?: AxisNode; __ecComponentInfo?: { mainType?: string } };
  const labels = new Map<number, string[]>();
  for (const { item, text } of chartDisplayItems()) {
    const label = (item as unknown as AxisNode).parent;
    const tick = /^label_(\d+)$/.exec(label?.anid ?? '');
    if (!tick) continue;
    let axis = label?.parent;
    while (axis && !axis.__ecComponentInfo) axis = axis.parent;
    if (axis?.__ecComponentInfo?.mainType !== 'xAxis') continue;
    const index = Number(tick[1]);
    const lines = labels.get(index) ?? [];
    lines.push(text);
    labels.set(index, lines);
  }
  return [...labels].sort(([a], [b]) => a - b).map(([, lines]) => lines);
};
fixture.chartLabelBoxes = labels => {
  return chartDisplayItems().flatMap(({ item, text }) => {
    if (labels.length && !labels.includes(text)) return [];
    const { x, y, width, height } = item.getBoundingRect();
    const [a, b, c, d, e, f] = item.transform ?? [1, 0, 0, 1, 0, 0];
    const corners = [[x, y], [x + width, y], [x + width, y + height], [x, y + height]]
      .map(([u, v]) => [a * u + c * v + e, b * u + d * v + f]);
    return [{ label: text, corners }];
  });
};

const query = new URLSearchParams(location.search);
const surface = query.get('surface');
const browserAnswer = fixture.fixtureAnswer ?? '';
// Only the fields read by the drawer in this scenario are populated by the fixture.
const config = {
  title: '表单助手', entityType: 'PURCHASE_ORDER', welcomeMessage: '请描述需求',
  examples: [], fields: [{ key: 'supplier', label: '供应商', required: true }], tutorialSteps: [],
} as AiEntryConfig;
const Employee = {
  setup() {
    const input = ref('');
    const answer = ref('');
    return () => h(DigitalEmployeeConversation, {
      modelValue: input.value, 'onUpdate:modelValue': (value: string) => { input.value = value; },
      response: answer.value, onSend: () => { answer.value = browserAnswer; },
      busy: false, error: '', resultTitle: '查询结果', employeeName: '数字员工',
    });
  },
};
const router = createRouter({
  history: createWebHistory(),
  routes: [{ path: location.pathname, name: 'AnalyticsAIReports', component: surface === 'report' ? AIReports : surface === 'drawer'
    ? { render: () => h(AiEntryDrawer, { modelValue: true, config }) }
    : surface === 'side' ? Employee : AIQuery },
  { path: '/tests/ask-format/reports/:reportId', name: 'AnalyticsAIReportDetail', component: AIReports }],
});
const app = createApp({ render: () => h(ElConfigProvider, { locale: elementLocale.value }, () => h(RouterView)) });
const pinia = createPinia();
registerEChartsTheme();
app.use(pinia).use(i18n).use(ElementPlus).use(NuxtUI).use(router);
for (const [name, component] of Object.entries(icons)) app.component(name, component);
useAuthStore(pinia).setUser({
  id: 1, username: 'local-fixture', userType: 'factory',
  factoryUser: { factoryId: 'F006', role: 'factory_super_admin', factoryType: 'FACTORY' },
} as Parameters<ReturnType<typeof useAuthStore>['setUser']>[0]);
usePermissionStore(pinia).setRole('factory_super_admin', 'F006', 'FACTORY', 1, { skipDbLoad: true });
if (query.has('locale')) setExplicitLocale(query.get('locale') ?? undefined);
await router.isReady();
app.mount('#app');
