import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter, type RouteRecordRaw } from 'vue-router';

/**
 * 工序投入产出 → 过程抽检记录 的提示句随语言：it-IT 读到意大利语；
 * en 的句号紧贴链接文字（之前模板换行在链接和句号之间多出一个空格 "records ."）。
 */
const state = vi.hoisted(() => ({ auth: { factoryId: 'FOOD_X', currentRole: 'quality_manager' } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => state.auth }));
vi.mock('@/store/modules/permission', async (original) => ({
  ...(await original<typeof import('@/store/modules/permission')>()),
  usePermissionStore: () => ({ canAccess: () => true }),
}));
vi.mock('@/api/request', async (original) => ({
  ...(await original<typeof import('@/api/request')>()),
  get: vi.fn().mockResolvedValue({ success: true, data: [] }),
}));

import officialRouter from '@/router';
import { loadLocaleModule } from '@/i18n';
import { setExplicitLocale, setLocaleContext } from '@/i18n/preferences';
import Page from '../ProcessIOComparison.vue';

afterEach(() => {
  localStorage.clear();
  setLocaleContext();
});

const Blank = { template: '<div />' };
/** 路由名、路径、meta 用真实路由表，页面换成空壳：装插件会触发首次导航，真页面懒加载会拖到用例结束后才失败。 */
function withoutPages(routes: readonly RouteRecordRaw[]): RouteRecordRaw[] {
  return routes.map((route) => ({
    ...route,
    ...(route.component ? { component: Blank } : {}),
    ...(route.children ? { children: withoutPages(route.children) } : {}),
  }) as RouteRecordRaw);
}

async function legendText() {
  const router = createRouter({ history: createMemoryHistory(), routes: withoutPages(officialRouter.options.routes) });
  const page = mount(Page, { global: { plugins: [ElementPlus, router] } });
  await router.isReady();
  await flushPromises();
  const view = page.get('.rate-legend');
  const text = view.text();
  const link = view.get('a').text();
  page.unmount();
  return { text, link };
}

describe('工序投入产出 → 过程抽检记录 提示句多语言', () => {
  it('it-IT 读到意大利语，句号紧贴链接', async () => {
    await loadLocaleModule('quality');
    setExplicitLocale('it-IT');
    const { text, link } = await legendText();
    expect(link).toBe('Qualità → Registro controlli di processo');
    expect(text).toContain('I controlli peso a campione e le altre fasi di controllo qualità si trovano in');
    expect(text).toContain('Registro controlli di processo.');
    expect(text).not.toContain('processo .');
  });

  it('en-US：句号前没有多余空格', async () => {
    await loadLocaleModule('quality');
    setExplicitLocale('en-US');
    const { text } = await legendText();
    expect(text).toContain('Quality → Process check records.');
    expect(text).not.toContain('records .');
  });

  it('zh-CN 基线不变', async () => {
    await loadLocaleModule('quality');
    const { link } = await legendText();
    expect(link).toBe('质检 → 过程抽检记录');
  });
});
