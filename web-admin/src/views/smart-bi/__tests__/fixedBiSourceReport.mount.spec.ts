import { describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { ref, shallowRef } from 'vue';
import { whenLocaleReady } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';

const sourceState = ref<'pending' | 'blacklake' | 'native' | 'failed'>('blacklake');
vi.mock('@/composables/useFixedBiSource', () => ({
  explicitNativeBiSource: Symbol('explicitNativeBiSource'),
  useFixedBiSource: () => ({ state: sourceState, overview: shallowRef(null), period: ref(['2026-11-01', '2026-11-26']), reload: vi.fn() }),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ isFactoryViewReadOnly: false, factoryId: 'LIUSHANMEN', factoryType: 'FOOD' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canAccessSmartBI: () => true }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({ replace: vi.fn() }) }));
vi.mock('../BlacklakeFixedBoard.vue', () => ({ default: { name: 'BlacklakeFixedBoard', props: ['module'], template: '<div class="test-board">{{ module }}</div>' } }));
import SourcePage from '../FixedBiSourcePage.vue';

const stubs = { ElRadioGroup: { template: '<div><slot /></div>' }, ElRadioButton: { template: '<span><slot /></span>' }, ElTabs: true, ElTabPane: true, ElAlert: true, ElButton: true };

describe('AI 经营报告在黑湖厂的黑湖页签', () => {
  it('显示黑湖报告板并说明存档在本系统，不把本系统的销售存档当作黑湖报告', async () => {
    sourceState.value = 'blacklake';
    const w = mount(SourcePage, { props: { page: 'report' }, slots: { default: '<div class="native-archive">native</div>' }, global: { stubs } });
    await flushPromises();
    expect(w.get('.test-board').text()).toBe('report');
    expect(w.find('.native-archive').exists()).toBe(false);
    expect(w.get('[data-testid="report-archive-note"]').text()).toContain('本系统');
    w.unmount();
  });
  it('非黑湖厂照旧显示本系统报告', async () => {
    sourceState.value = 'native';
    const w = mount(SourcePage, { props: { page: 'report' }, slots: { default: '<div class="native-archive">native</div>' }, global: { stubs } });
    await flushPromises();
    expect(w.find('.native-archive').exists()).toBe(true);
    expect(w.find('.test-board').exists()).toBe(false);
    w.unmount();
  });
  it('updates the archive notice and source tabs in the same mount', async () => {
    sourceState.value = 'blacklake';
    const w = mount(SourcePage, { props: { page: 'report' }, global: { stubs } });
    try {
      for (const [locale, tab, note] of [
        ['en-US', 'This system', 'Archived AI reports'],
        ['it-IT', 'Questo sistema', 'I report AI archiviati'],
        ['zh-CN', '本系统', 'AI 存档报告'],
      ] as const) {
        setExplicitLocale(locale);
        await whenLocaleReady();
        await flushPromises();
        expect(w.get('[data-testid="fixed-bi-source"]').text()).toContain(tab);
        expect(w.get('[data-testid="report-archive-note"]').text()).toContain(note);
        expect(w.text()).not.toContain('common.blacklakeFixed.');
      }
    } finally {
      w.unmount();
      setExplicitLocale();
      await whenLocaleReady();
    }
  });
});
