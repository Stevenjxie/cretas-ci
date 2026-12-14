import { afterEach, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { defineComponent, h } from 'vue';
import request from '@/api/request';
import { setExplicitLocale } from '@/i18n/preferences';
import { useWorkspaceStore } from '@/store/modules/workspace';
import Dashboard from '@/views/production/labor-efficiency/dashboard.vue';
import WorkspaceRouteCache from '../WorkspaceRouteCache.vue';

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/components/compat/messages', () => ({ useCompatMessages: () => ({ ElMessage: vi.fn() }) }));
vi.mock('@/views/smart-bi/components/ChartInsight.vue', () => ({ default: { render: () => null } }));
vi.mock('echarts', () => ({ getInstanceByDom: () => ({ setOption: vi.fn() }) }));

const originalAdapter = request.defaults.adapter;
const path = '/production/labor-efficiency/dashboard';
afterEach(() => {
  request.defaults.adapter = originalAdapter;
  useWorkspaceStore().$dispose();
  setExplicitLocale();
  sessionStorage.clear();
});

function start(waitForEnglish?: Promise<void>) {
  setExplicitLocale('en-US');
  setActivePinia(createPinia());
  const workspace = useWorkspaceStore();
  workspace.openRoute({ path, fullPath: path });
  const languages: string[] = [];
  request.defaults.adapter = async config => {
    const summary = config.url?.endsWith('/labor-efficiency/achievement-summary');
    const language = String(config.headers.get('Accept-Language'));
    if (summary) {
      languages.push(language);
      if (language === 'en-US') await waitForEnglish;
    }
    const productName = language === 'it-IT' ? 'Tutti i prodotti' : 'All products';
    const data = summary ? [{ productTypeId: null, productName, batchCount: 1, batchItems: [] }] : [];
    return { config, status: 200, statusText: 'OK', headers: {}, data: { success: true, data } };
  };

  const Host = defineComponent({ setup: () => () => h(WorkspaceRouteCache, {
    component: h(Dashboard),
    activeKey: workspace.cacheKeyFor(workspace.activeKey),
    cacheKeys: workspace.tabs.map(tab => workspace.cacheKeyFor(tab.key)),
  }) });
  const wrapper = mount(Host, { global: {
    stubs: {
      CompatRow: true, CompatCol: true, UCard: true, UEmpty: true, ElCard: true,
      CompatForm: { render: () => null }, CompatDrawer: { render: () => null },
      DateWindowFallbackNotice: true, UAlert: true,
    },
    renderStubDefaultSlot: true,
    directives: { loading: {} },
  } });
  return { wrapper, languages, workspace };
}

it('refetches the mounted summary in the new language and preserves dirty tabs', async () => {
  const { wrapper, languages, workspace } = start();
  await flushPromises();
  expect(wrapper.get('.card-title').text()).toBe('All products');
  workspace.openRoute({ path: '/create', fullPath: '/create' });
  workspace.openRoute({ path: '/list', fullPath: '/list' });
  workspace.openRoute({ path, fullPath: path });
  setExplicitLocale('it-IT');
  await flushPromises();
  expect(languages).toEqual(['en-US', 'it-IT']);
  expect(wrapper.get('.card-title').text()).toBe('Tutti i prodotti');
  expect(workspace.cacheKeyFor('/create')).toBe('/create');
  expect(workspace.cacheKeyFor('/list')).not.toBe('/list');
});

it('isolates a late English response from the Italian page instance', async () => {
  let release!: () => void;
  const { wrapper, languages } = start(new Promise<void>(resolve => { release = resolve; }));
  await flushPromises();
  expect(languages).toEqual(['en-US']);
  setExplicitLocale('it-IT');
  await flushPromises();
  expect(wrapper.get('.card-title').text()).toBe('Tutti i prodotti');
  release();
  await flushPromises();
  expect(languages).toEqual(['en-US', 'it-IT']);
  expect(wrapper.get('.card-title').text()).toBe('Tutti i prodotti');
});
