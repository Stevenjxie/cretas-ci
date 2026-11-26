import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { nextTick, reactive } from 'vue';
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { i18n, loadLocaleModule } from '@/i18n';

const state = vi.hoisted(() => ({ get: vi.fn() }));
const route = reactive<{ query: Record<string, string> }>({ query: {} });
vi.mock('vue-router', () => ({ useRoute: () => route, useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('@/composables/useListSummary', () => ({ useListSummary: () => ({ summary: null, loading: false }) }));
vi.mock('@/composables/useCreateAndReturn', () => ({ useCreateAndReturn: () => ({ goCreate: vi.fn() }) }));
vi.mock('@/api/request', () => ({
  get: (...a: unknown[]) => state.get(...a), post: vi.fn(), put: vi.fn(),
}));
import DefectsPage from '../list.vue';
import { nuxtUiStubs } from '@/__tests__/helpers/nuxtUiStubs';

beforeAll(() => loadLocaleModule('quality'));

function mountPage() {
  return mount(DefectsPage, { global: { plugins: [ElementPlus, i18n], stubs: nuxtUiStubs } });
}

beforeEach(() => {
  state.get.mockImplementation((url: string) => Promise.resolve({
    success: true,
    data: url.endsWith('/quality-defects')
      ? { content: [{ id: 'd1', status: 'OPEN', defectType: 'OTHER', quantity: 1, createdAt: '2026-11-18T16:11:47.553691' }], totalElements: 1 }
      : [],
  }));
});

describe('不良列表「登记时间」', () => {
  it('显示 YYYY-MM-DD HH:mm:ss, 不露 ISO 的 T 和微秒', async () => {
    const w = mountPage();
    await flushPromises();
    expect(w.text()).toContain('2026-11-18 16:11:47');
    expect(w.text()).not.toContain('2026-11-18T16:11:47');
    expect(w.text()).not.toContain('553691');
    w.unmount();
  });
});

it('切换全局语言时，不良页签和字典文案同步更新', async () => {
  const originalLocale = i18n.global.locale.value;
  const wrapper = mountPage();
  await flushPromises();
  await wrapper.get('#tab-dictionary').trigger('click');
  try {
    for (const [locale, incidents, dictionary, distribution] of [
      ['zh-CN', '不良事件', '不良项字典', '不良分项分布'],
      ['en-US', 'Defect incidents', 'Defect dictionary', 'Defect distribution'],
      ['it-IT', 'Eventi di difetto', 'Dizionario difetti', 'Distribuzione dei difetti'],
    ]) {
      i18n.global.locale.value = locale;
      await nextTick();
      expect(wrapper.get('#tab-incidents').text()).toBe(incidents);
      expect(wrapper.get('#tab-dictionary').text()).toBe(dictionary);
      expect(wrapper.get('#pane-dictionary h3').text()).toBe(distribution);
    }
  } finally {
    i18n.global.locale.value = originalLocale;
  }
});
