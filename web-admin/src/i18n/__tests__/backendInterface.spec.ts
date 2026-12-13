import { afterEach, expect, it, vi } from 'vitest';
import { shallowMount, flushPromises } from '@vue/test-utils';
import { defineComponent, provide, toRef } from 'vue';
import { interfaceCatalog } from '@/__tests__/helpers/interfaceCatalog';
import { setExplicitLocale } from '../preferences';
import Batch from '@/views/production/batches/detail.vue';
import Dashboard from '@/views/production/labor-efficiency/dashboard.vue';
import Release from '@/views/quality/release/index.vue';

const api = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('@/api/request', () => api);
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canWrite: () => false, canAccess: () => false, canViewPrice: false }),
}));
vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: '42' }, query: {} }), useRouter: () => ({}),
}));
vi.mock('echarts', () => ({ getInstanceByDom: () => null }));
vi.mock('@/api/factory', () => ({ getOperatorUsers: async () => ({ success: true, data: [] }) }));

const slot = { template: '<div><slot /></div>' };
const global = {
  directives: { loading: () => {} },
  stubs: {
    UCard: slot, UBadge: true, UButton: true, UEmpty: true,
    RouterLink: true, ElImage: true, ElTableColumn: true, ElTable: true, ElOption: true, ElSelect: true, ElCard: slot,
    ElTimeline: slot, ElTimelineItem: slot, CompatDescriptions: slot, CompatDescriptionsItem: slot,
    CompatRow: slot, CompatCol: slot, CompatTabs: slot, CompatTabPane: slot, CompatTag: slot,
    CompatTable: defineComponent({
      props: ['data'],
      setup(props) { provide('rows', toRef(props, 'data')); },
      template: '<div><slot /></div>',
    }),
    CompatTableColumn: { inject: ['rows'], template: '<div><slot v-for="row in rows" :row="row" /></div>' },
  },
};

afterEach(() => setExplicitLocale());

it.each([
  ['en-US', 'Batch created', 'Production started', 'Production completed', 'Created from plan', 'Cancellation reason', 'All products', 'Work in progress'],
  ['it-IT', 'Lotto creato', 'Produzione avviata', 'Produzione completata', 'Creato dal piano', "Motivo dell\'annullamento", 'Tutti i prodotti', 'Semilavorato in lavorazione'],
])('renders %s server labels and keeps the plan number and reason', async (locale, created, started, completed, plan, reason, all, wip) => {
  setExplicitLocale(locale);
  const labels = interfaceCatalog(locale);
  const responses: Record<string, unknown> = {
    '/F006/processing/batches/42': {
      batchNumber: 'B42', status: 'COMPLETED',
      notes: labels['batch.plan'].replace('{0}', 'P-42') + '\n' + labels['batch.reason'].replace('{0}', 'customer #7'),
    },
    '/F006/processing/batches/42/timeline': ['created', 'started', 'completed'].map(key => ({ event: labels['batch.' + key] })),
    '/F006/labor-efficiency/achievement-summary': [{ productTypeId: null, productName: labels['labor.all'], batchCount: 1, batchItems: [] }],
    '/F006/qc-release/pending': [{ targetType: 'WIP_MATERIAL_BATCH', formLabel: labels['qc.wip'], batchNumber: 'W42' }],
  };
  api.get.mockImplementation(async (url: string) => ({ success: true, data: responses[url] ?? [] }));
  const batch = shallowMount(Batch, { global });
  const dashboard = shallowMount(Dashboard, { global });
  const release = shallowMount(Release, { global });
  await flushPromises();
  expect(batch.findAll('.timeline-content strong').map(el => el.text())).toEqual([created, started, completed]);
  expect(batch.text()).toContain(plan + ' P-42');
  expect(batch.text()).toContain(reason + ': customer #7');
  expect(dashboard.get('.card-title').text()).toBe(all);
  expect(release.get('[data-testid="qc-pending-table"]').text()).toContain(wip);
});
