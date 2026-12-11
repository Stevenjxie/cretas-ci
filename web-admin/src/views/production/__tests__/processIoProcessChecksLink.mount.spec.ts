import { flushPromises, mount } from '@vue/test-utils';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import ElementPlus from 'element-plus';
import { describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import { withoutPages } from './withoutRoutePages';

/** 抽检记录链接: 判定走真实路由表的 meta 和守卫的同一组函数, 只替身登录角色与模块权限。 */
const state = vi.hoisted(() => ({
  auth: { factoryId: 'FOOD_X', currentRole: '' },
  modules: new Set<string>(),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => state.auth }));
vi.mock('@/store/modules/permission', async (original) => ({
  ...(await original<typeof import('@/store/modules/permission')>()),
  usePermissionStore: () => ({ canAccess: (module: string) => state.modules.has(module) }),
}));
vi.mock('@/api/request', async (original) => ({
  ...(await original<typeof import('@/api/request')>()),
  get: vi.fn().mockResolvedValue({ success: true, data: [] }),
}));

import officialRouter from '@/router';
import Page from '../ProcessIOComparison.vue';

const target = officialRouter.resolve({ name: 'QualityProcessChecks' });

async function legend(role: string, modules: string[]) {
  state.auth.currentRole = role;
  state.modules = new Set(modules);
  // 同一份路由表, 不装导航守卫 (本用例不发生跳转)
  const router = createRouter({ history: createMemoryHistory(), routes: withoutPages(officialRouter.options.routes) });
  const page = mount(Page, { global: { plugins: [ElementPlus, router], stubs: nuxtPilotStubs } });
  await router.isReady();
  await flushPromises();
  const view = page.get('.rate-legend');
  const result = { text: view.text(), links: view.findAll('a').map((a) => a.attributes('href')) };
  page.unmount();
  return result;
}

describe('工序投入产出 → 过程抽检记录 链接', () => {
  it('仪器自检: 目标路由存在且带模块和角色限制', () => {
    expect(target.path).toBe('/quality/process-checks');
    expect(target.meta.module).toBe('quality');
    expect((target.meta.roles as string[]).length).toBeGreaterThan(0);
  });

  it.each(target.meta.roles as string[])('%s 有质检模块: 给链接', async (role) => {
    const view = await legend(role, ['production', 'quality']);
    expect(view.links).toEqual(['/quality/process-checks']);
    expect(view.text).toContain('质检 → 过程抽检记录');
  });

  it.each([
    ['角色不在路由名单', 'production_manager', ['production', 'quality']],
    ['角色在名单但没有质检模块', 'quality_manager', ['production']],
  ])('%s: 只有文字', async (_reason, role, modules) => {
    const view = await legend(role, modules);
    expect(view.links).toEqual([]);
    expect(view.text).toContain('质检 → 过程抽检记录');
  });
});
