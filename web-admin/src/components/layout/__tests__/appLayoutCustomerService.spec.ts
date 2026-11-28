import { afterEach, expect, it, vi } from 'vitest';
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils';
import { createPinia } from 'pinia';
import { defineComponent, h, reactive } from 'vue';
import { createMemoryHistory, createRouter } from 'vue-router';
import AppLayout from '../AppLayout.vue';

const state = vi.hoisted(() => ({ auth: null as null | { factoryId: string; currentRole: string } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => state.auth }));
vi.mock('@/store/modules/app', () => ({ useAppStore: () => ({ initResponsive() {}, isMobile: false, currentSidebarWidth: 220 }) }));
let wrapper: VueWrapper | undefined;
afterEach(() => { wrapper?.unmount(); vi.unstubAllEnvs(); });

async function mountLayout(): Promise<VueWrapper> {
  state.auth = reactive({ factoryId: 'LOCAL_A', currentRole: 'factory_super_admin' });
  const Page = defineComponent({ setup: () => () => h('div', '页面') });
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/page', component: Page, meta: { title: '页面' } }] });
  await router.push('/page'); await router.isReady();
  const mounted = mount(AppLayout, { global: { plugins: [createPinia(), router], stubs: {
    AppSidebar: true, AppHeader: true, WorkspaceTabs: true, WorkspaceReferencePane: true,
    ReturnBanner: true, InlineCustomerService: true, GlobalAiControl: true,
  } } });
  await flushPromises();
  return mounted;
}

it('没配置客服地址时不显示右下角客服气泡（客户点开只会看到配置说明和环境变量名）', async () => {
  vi.stubEnv('VITE_CUSTOMER_SERVICE_URL', '');
  wrapper = await mountLayout();
  expect(wrapper.findComponent({ name: 'InlineCustomerService' }).exists()).toBe(false);
});

it('配置了客服地址时照常显示客服气泡', async () => {
  vi.stubEnv('VITE_CUSTOMER_SERVICE_URL', 'https://cs.example.test/chat');
  wrapper = await mountLayout();
  expect(wrapper.findComponent({ name: 'InlineCustomerService' }).exists()).toBe(true);
});
