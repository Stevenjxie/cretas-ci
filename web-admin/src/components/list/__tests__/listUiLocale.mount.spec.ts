import { defineComponent, ref } from 'vue';
import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, describe, expect, it, vi } from 'vitest';
import ElementPlus from 'element-plus';
import { requestLanguage } from '@/i18n/network';
import { setExplicitLocale } from '@/i18n/preferences';
import { useListSummary } from '@/composables/useListSummary';
import { useWorkflowStats } from '@/composables/useWorkflowStats';
import WorkflowBar from '@/components/workflow/WorkflowBar.vue';
import type { WorkflowModule } from '@/types/workflow';
import TableFooter from '../TableFooter.vue';
import ViewModeSwitcher from '../ViewModeSwitcher.vue';

const io = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock('@/api/request', () => io);
vi.mock('@/composables/useFactoryId', () => ({ useFactoryId: () => ref('TEST') }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canViewPrice: true, canViewPurchasePrice: true }),
}));
vi.mock('vue-router', () => ({ useRoute: () => ({ name: 'test-list' }) }));

const modules: WorkflowModule[] = ['production', 'purchase', 'sales', 'finance', 'inventory'];
const workflowLabels = {
  'zh-CN': [
    ['待生产', '进行中', '已完成'], ['待审', '进行中', '已完成'], ['待审', '进行中', '已完成'],
    ['待开票', '待回款', '已收款'], ['需关注', '使用中', '可用'],
  ],
  'en-US': [
    ['Awaiting production', 'In progress', 'Completed'], ['Pending review', 'In progress', 'Completed'],
    ['Pending review', 'In progress', 'Completed'], ['Awaiting invoice', 'Awaiting payment', 'Payment received'],
    ['Needs attention', 'In use', 'Available'],
  ],
  'it-IT': [
    ['In attesa di produzione', 'In corso', 'Completati'], ['In attesa di verifica', 'In corso', 'Completati'],
    ['In attesa di verifica', 'In corso', 'Completati'], ['Da fatturare', 'In attesa di incasso', 'Incassati'],
    ['Da monitorare', 'In uso', 'Disponibili'],
  ],
};
const viewLabels = {
  'zh-CN': ['表格', '卡片', '看板', '时间线', '日历'],
  'en-US': ['Table', 'Cards', 'Kanban', 'Timeline', 'Calendar'],
  'it-IT': ['Tabella', 'Schede', 'Kanban', 'Cronologia', 'Calendario'],
};
const footerLabels = {
  'zh-CN': ['共', '0条', '总金额', '平均金额', '退货金额'],
  'en-US': ['Total', '0 records', 'Total amount', 'Average amount', 'Return amount'],
  'it-IT': ['Totale', '0 record', 'Importo totale', 'Importo medio', 'Importo del reso'],
};
const locales = ['zh-CN', 'en-US', 'it-IT'] as const;

afterEach(() => {
  setExplicitLocale();
  vi.resetAllMocks();
});

describe('shared list controls with localized API responses', () => {
  it.each([['it-IT', 'Quantità pianificata', 'sacchetto'], ['en-US', 'Planned quantity', 'bag']] as const)(
    'translates grouped production units in %s', (locale, label, unit) => {
      setExplicitLocale(locale);
      const wrapper = mount(TableFooter, {
        global: { plugins: [ElementPlus] },
        props: { stats: [
          ...[650, 0].map(value => ({ label, localizedLabel: `${label} (袋)`, localizedUnit: '袋', value })),
          { label: 'Rate', localizedLabel: 'Rate (袋)', unit: '%', format: 'percent', value: 0 },
          { label: 'Custom (QX)', unit: 'QX', value: 3 },
        ] },
      });
      try {
        expect(wrapper.get('.stats').text()).not.toMatch(/\p{Script=Han}/u);
        expect(wrapper.findAll('.stat-label').map(node => node.text())).toEqual([
          `${label} (${unit})`, `${label} (${unit})`, `Rate (${unit})`, 'Custom (QX)',
        ]);
        expect(wrapper.findAll('.stat-value').map(node => node.text())).toEqual([`650 ${unit}`, `0 ${unit}`, '0.0%', '3QX']);
      } finally { wrapper.unmount(); }
    },
  );

  it('renders every changed label and updates mounted controls when language changes', async () => {
    io.get.mockImplementation(async (url: string) => {
      const module = modules.find(value => url.endsWith('/' + value))!;
      const codes = ['pending', 'in_progress', 'done'];
      const statuses = ['PENDING', 'IN_PROGRESS', 'DONE'];
      const nodes = workflowLabels['zh-CN'][modules.indexOf(module)].map((label, index) =>
        ({ id: codes[index], status: statuses[index], label, count: index }),
      );
      return { success: true, data: { module, nodes } };
    });
    io.post.mockImplementation(async () => {
      const language = requestLanguage() as typeof locales[number];
      const [total, count, totalAmount, averageAmount, returnAmount] = footerLabels[language];
      return {
        success: true,
        data: {
          stats: [
            { label: '共', unit: '条', localizedLabel: total, localizedUnit: count.slice(1), format: 'number', value: 0 },
            { label: '总金额', localizedLabel: totalAmount, format: 'currency', value: 12, canViewPrice: true },
            { label: '平均金额', localizedLabel: averageAmount, format: 'currency', value: 6, canViewPrice: true },
            { label: '退货金额', localizedLabel: returnAmount, format: 'currency', value: 5, canViewPrice: true },
          ],
        },
      };
    });
    const Harness = defineComponent({
      components: { WorkflowBar, TableFooter, ViewModeSwitcher },
      setup() {
        const workflows = modules.map(module => useWorkflowStats(ref('TEST'), module).stats);
        const { summary, loading } = useListSummary('salesOrder', ref({}));
        return { workflows, summary, loading };
      },
      template: `
        <WorkflowBar v-for="(workflow, index) in workflows" :key="index" :nodes="workflow.value?.nodes ?? []" />
        <ViewModeSwitcher model-value="table" />
        <TableFooter :stats="summary?.stats ?? []" :loading="loading" />
      `,
    });
    setExplicitLocale('zh-CN');
    const wrapper = mount(Harness, { global: { plugins: [ElementPlus] } });
    try {
      for (const locale of locales) {
        setExplicitLocale(locale);
        await flushPromises();
        expect(wrapper.findAll('.workflow-node .label').map(node => node.text())).toEqual(workflowLabels[locale].flat());
        expect(wrapper.findAll('.el-radio-button__inner').map(node => node.text())).toEqual(viewLabels[locale]);
        const [total, count, ...amounts] = footerLabels[locale];
        expect(wrapper.findAll('.stat-label').map(node => node.text())).toEqual([total, ...amounts]);
        expect(wrapper.get('.stat-value').text()).toBe(count);
        const accessibleStatuses = wrapper.findAll('.status-summary-item').map(node => node.attributes('aria-label'));
        expect(accessibleStatuses).toHaveLength(15);
        expect(wrapper.text()).not.toMatch(/(?:common|list-ui)\.[\w.-]+/);
        if (locale !== 'zh-CN') {
          expect(wrapper.text()).not.toMatch(/\p{Script=Han}/u);
          expect(accessibleStatuses.join(' ')).not.toMatch(/\p{Script=Han}/u);
        }
      }
      expect(io.get).toHaveBeenCalledTimes(5);
      expect(io.post).toHaveBeenCalledTimes(3);
    } finally {
      wrapper.unmount();
    }
  });
});
