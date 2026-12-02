import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
const fixture = vi.hoisted(() => ({
  frame: false,
  route: null as unknown as { path: string; fullPath: string; name: string; meta: object; query: object },
  get: vi.fn(),
  auth: { factoryId: 'F006', currentRole: 'factory_super_admin', user: { id: 1309 }, isPlatform: false },
}))
vi.mock('@/api/request', () => ({ default: { get: fixture.get } }))
vi.mock('@/demo/tour/frame', () => ({ isTourFrame: () => fixture.frame }))
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => fixture.auth }))
vi.mock('@/store/modules/app', () => ({ useAppStore: () => ({ initResponsive: vi.fn(), isMobile: false, currentSidebarWidth: 220 }) }))
vi.mock('@/store/modules/workspace', () => ({ useWorkspaceStore: () => ({ tabs: [{ key: 'demo' }], setScope: vi.fn(), openRoute: vi.fn(), cacheKeyFor: (s: string) => s }), workspaceRouteKey: () => 'demo' }))
vi.mock('vue-router', async () => {
  const { reactive } = await import('vue')
  fixture.route = reactive({ path: '/demo-flow', fullPath: '/demo-flow', name: 'demo', meta: {}, query: {} })
  return { useRoute: () => fixture.route, useRouter: () => ({ replace: vi.fn() }) }
})
import { sandboxSession } from '@/demo/f006Sandbox'
import Layout from '../AppLayout.vue'
const RouterView = defineComponent({ setup: (_p, { slots }) => () => slots.default?.({ Component: h('div', { 'data-business-view': 'true' }) }) })
function create() { return mount(Layout, { shallow: true, global: { stubs: { 'router-view': RouterView } } }) }
beforeEach(() => {
  sandboxSession.value = null; localStorage.clear(); fixture.frame = false; fixture.route.name = 'demo'
  fixture.get.mockReset(); fixture.get.mockResolvedValue({ success: true, data: { canStart: true, canRecover: true, hasActiveSession: false } })
})
it('keeps WorkspaceRouteCache mounted when entering the DemoTour route', async () => {
  const wrapper = create(); await flushPromises()
  const cache = wrapper.findComponent({ name: 'WorkspaceRouteCache' })
  expect(cache.exists()).toBe(true)
  expect(wrapper.find('anonymous-stub').exists()).toBe(false)
  fixture.route.name = 'DemoTour'; await nextTick()
  const after = wrapper.findComponent({ name: 'WorkspaceRouteCache' })
  expect(after.exists()).toBe(true)
  expect(after.vm).toBe(cache.vm)
  expect(after.props('activeKey')).toBe('')
  // Shallow mounting stubs the dynamic route component as <anonymous-stub>; it renders outside the cache.
  expect(wrapper.find('anonymous-stub').exists()).toBe(true)
  wrapper.unmount()
})
it('fails closed in frame mode when a per-user sandbox session is stored', async () => {
  const sessionId = '8ba01349-0595-4fa2-892a-18ce2f99986f'
  localStorage.setItem('cretas:f006:sandbox:v1:F006:1309', JSON.stringify({ sessionId, actor: 1309, factoryId: 'F006', status: 'READY' }))
  fixture.frame = true
  const wrapper = create(); await flushPromises()
  expect(sandboxSession.value?.sessionId).toBe(sessionId)
  expect(wrapper.find('el-result').exists()).toBe(true)
  expect(wrapper.find('[data-business-view]').exists()).toBe(false)
  expect(fixture.get).not.toHaveBeenCalled()
  wrapper.unmount()
  delete document.documentElement.dataset.tourRouteError
})
