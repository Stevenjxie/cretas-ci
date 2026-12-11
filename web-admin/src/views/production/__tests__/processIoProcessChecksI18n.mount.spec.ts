import { flushPromises, mount } from '@vue/test-utils';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import ElementPlus from 'element-plus';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import { withoutPages } from './withoutRoutePages';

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

async function legendText() {
  const router = createRouter({ history: createMemoryHistory(), routes: withoutPages(officialRouter.options.routes) });
  const page = mount(Page, { global: { plugins: [ElementPlus, router], stubs: nuxtPilotStubs } });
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
