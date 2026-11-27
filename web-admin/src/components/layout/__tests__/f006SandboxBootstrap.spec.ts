import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
const fixture = vi.hoisted(() => ({
  get: vi.fn(),
  setWorkspaceScope: vi.fn(),
  openWorkspaceRoute: vi.fn(),
  auth: { factoryId: 'F006' as string | undefined, currentRole: 'factory_super_admin', user: { id: 1309 } as { id?: number } | undefined, isPlatform: false },
}))
vi.mock('@/api/request', () => ({ default: { get: fixture.get } }))
vi.mock('@/store/modules/auth', async () => {
  const { reactive } = await import('vue')
  fixture.auth = reactive(fixture.auth)
  return { useAuthStore: () => fixture.auth }
})
vi.mock('@/store/modules/app', () => ({ useAppStore: () => ({ initResponsive: vi.fn(), isMobile: false, currentSidebarWidth: 220 }) }))
vi.mock('@/store/modules/workspace', () => ({ useWorkspaceStore: () => ({ tabs: [], setScope: fixture.setWorkspaceScope, openRoute: fixture.openWorkspaceRoute, cacheKeyFor: (s: string) => s }), workspaceRouteKey: () => 'demo' }))
vi.mock('vue-router', () => ({ useRoute: () => ({ path: '/demo-flow', fullPath: '/demo-flow', name: 'demo', meta: {}, query: {} }), useRouter: () => ({ replace: vi.fn() }) }))
import { sandboxSession } from '@/demo/f006Sandbox'
import { canStartDemo } from '@/demo/demoCapability'
import Layout from '../AppLayout.vue'
const RouterView = defineComponent({ setup: () => () => h('div', { 'data-business-view': 'true' }) })
function capability(hasActiveSession = false) {
  return { success: true, data: { canStart: true, canRecover: true, hasActiveSession } }
}
function create() { return mount(Layout, { shallow: true, global: { stubs: { 'router-view': RouterView } } }) }
beforeEach(() => { sandboxSession.value = null; localStorage.clear(); fixture.auth.factoryId = 'F006'; fixture.auth.user = { id: 1309 }; fixture.get.mockReset(); fixture.get.mockImplementation((path: string) => path.endsWith('/capability') ? Promise.resolve(capability()) : Promise.resolve({ success: true, data: null })); fixture.setWorkspaceScope.mockClear(); fixture.openWorkspaceRoute.mockClear() })
it('blocks navigation and business content once capability confirms an active session', async () => {
  let resolve!: (value: unknown) => void
  fixture.get.mockImplementation((path: string) => path.endsWith('/capability') ? Promise.resolve(capability(true)) : new Promise(r => { resolve = r }))
  const wrapper = create()
  expect(wrapper.find('[data-business-view]').exists()).toBe(true)
  await flushPromises()
  expect(wrapper.find('[data-business-view]').exists()).toBe(false)
  expect(wrapper.get('el-result').attributes('title')).toBe('正在核对演示状态')
  expect(wrapper.find('app-sidebar-stub').exists()).toBe(false)
  expect(wrapper.find('app-header-stub').exists()).toBe(false)
  expect(wrapper.find('global-ai-control-stub').exists()).toBe(false)
  resolve({ success: true, data: null }); await flushPromises()
  expect(wrapper.find('app-sidebar-stub').exists()).toBe(true)
  expect(wrapper.find('app-header-stub').exists()).toBe(true)
  expect(wrapper.find('global-ai-control-stub').exists()).toBe(true)
  wrapper.unmount()
})
it('reopens the current workspace tab when an active session is recovered after reload', async () => {
  let resolve!: (value: unknown) => void
  fixture.get.mockImplementation((path: string) => path.endsWith('/capability') ? Promise.resolve(capability(true)) : new Promise(r => { resolve = r }))
  const wrapper = create()
  await flushPromises()
  expect(wrapper.find('global-ai-control-stub').exists()).toBe(false)
  expect(fixture.openWorkspaceRoute).toHaveBeenCalledTimes(1)
  const id = '8ba01349-0595-4fa2-892a-18ce2f99986f'
  resolve({ success: true, data: { sessionId: id, actor: 1309, factoryId: 'F006', status: 'READY' } }); await flushPromises()
  expect(fixture.setWorkspaceScope).toHaveBeenLastCalledWith(`F006:sandbox:${id}`)
  expect(fixture.openWorkspaceRoute).toHaveBeenCalledTimes(2)
  const scopeOrder = fixture.setWorkspaceScope.mock.invocationCallOrder.at(-1)!
  expect(fixture.openWorkspaceRoute.mock.invocationCallOrder.at(-1)!).toBeGreaterThan(scopeOrder)
  expect(wrapper.find('app-sidebar-stub').exists()).toBe(true)
  expect(wrapper.find('global-ai-control-stub').exists()).toBe(true)
  wrapper.unmount()
})
it.each([undefined, {}])('renders business content without a user ID (%j)', async (user) => {
  fixture.auth.user = user
  const wrapper = create(); await flushPromises()
  expect(wrapper.find('[data-business-view]').exists()).toBe(true)
  expect(wrapper.find('el-result').exists()).toBe(false)
  expect(fixture.get).not.toHaveBeenCalled()
  fixture.auth.user = { id: 1309 }; await flushPromises()
  expect(wrapper.find('[data-business-view]').exists()).toBe(true)
  wrapper.unmount()
})
it('enables the demo entry for an eligible actor with no active session without recovering', async () => {
  const wrapper = create(); await flushPromises()
  expect(wrapper.find('[data-business-view]').exists()).toBe(true)
  expect(wrapper.find('el-result').exists()).toBe(false)
  expect(canStartDemo('F006', 1309, 'factory_super_admin')).toBe(true)
  expect(fixture.get.mock.calls.map(([path]) => path)).toEqual(['/F006/demo-sandbox/capability'])
  wrapper.unmount()
})
it('ignores a previously selected factory capability that returns after switching', async () => {
  let resolve!: (value: unknown) => void
  fixture.get.mockImplementation((path: string) => path.startsWith('/F006/')
    ? new Promise(r => { resolve = r })
    : Promise.resolve({ success: true, data: { canStart: false, canRecover: false, hasActiveSession: false } }))
  const wrapper = create(); await flushPromises()
  fixture.auth.factoryId = 'LIUSHANMEN'; await nextTick()
  resolve(capability(true)); await flushPromises()
  expect(wrapper.find('[data-business-view]').exists()).toBe(true)
  expect(wrapper.find('el-result').exists()).toBe(false)
  expect(fixture.get.mock.calls.map(([path]) => path)).toEqual([
    '/F006/demo-sandbox/capability', '/LIUSHANMEN/demo-sandbox/capability',
  ])
  wrapper.unmount()
})
it.each([
  ['HTTP 404', () => Promise.reject({ response: { status: 404 } })],
  ['network error', () => Promise.reject(new Error('Network Error'))],
  ['missing response', () => Promise.resolve(undefined)],
  ['pending response', () => new Promise(() => {})],
])('renders LIUSHANMEN business content without demo access on capability %s', async (_label, response) => {
  fixture.auth.factoryId = 'LIUSHANMEN'
  fixture.auth.user = { id: 8041 }
  fixture.get.mockImplementation(response)
  const wrapper = create(); await flushPromises()
  expect(wrapper.find('[data-business-view]').exists()).toBe(true)
  expect(wrapper.find('app-header-stub').exists()).toBe(true)
  expect(wrapper.find('app-sidebar-stub').exists()).toBe(true)
  expect(wrapper.find('el-result').exists()).toBe(false)
  expect(canStartDemo('LIUSHANMEN', 8041, 'factory_super_admin')).toBe(false)
  expect(fixture.get).toHaveBeenCalledExactlyOnceWith('/LIUSHANMEN/demo-sandbox/capability', { _silent: true })
  wrapper.unmount()
})
it('preserves the recovery overlay when the active-session request fails after confirmation', async () => {
  fixture.get.mockImplementation((path: string) => path.endsWith('/capability')
    ? Promise.resolve(capability(true))
    : Promise.reject(new Error('manager unavailable')))
  const wrapper = create(); await flushPromises()
  expect(wrapper.find('[data-business-view]').exists()).toBe(false)
  expect(wrapper.get('el-result').attributes('sub-title')).toBe('无法核对演示状态，请重试')
  wrapper.unmount()
})
it('leaves a platform factory view on its existing read-only path', async () => {
  fixture.auth.isPlatform = true
  const wrapper = create()
  try {
    await flushPromises()
    expect(wrapper.find('[data-business-view]').exists()).toBe(true)
    expect(fixture.get).not.toHaveBeenCalled()
  } finally {
    wrapper.unmount()
    fixture.auth.isPlatform = false
  }
})
