import { mount } from '@vue/test-utils';
import { afterEach, expect, it } from 'vitest';
import { setExplicitLocale, setLocaleContext } from '@/i18n/preferences';
import { whenLocaleReady } from '@/i18n';
import { menuTitle, navigationLabel } from '@/i18n/navigation';
import WorkspaceReferencePane from '../WorkspaceReferencePane.vue';

afterEach(() => { localStorage.clear(); setLocaleContext(); });

it('translates a retained production tab in the reference pane on language changes', async () => {
  const path = '/production/plans';
  const title = menuTitle('production_plans');
  const pane = mount(WorkspaceReferencePane, {
    props: { tab: { key: path, path, fullPath: path, title, dirty: false, openedAt: 1 } },
    global: { stubs: { ElButton: { template: '<button><slot /></button>' } } },
  });
  for (const locale of ['en-US', 'it-IT', 'zh-CN'] as const) {
    setExplicitLocale(locale);
    await whenLocaleReady();
    const label = navigationLabel(title);
    expect(pane.get('strong').text()).toContain(label);
    expect(pane.get('iframe').attributes('title')).toContain(label);
    if (locale !== 'zh-CN') expect(pane.html()).not.toMatch(/\p{Script=Han}/u);
    await pane.get('button').trigger('click');
    if (locale !== 'zh-CN') expect(pane.text()).not.toMatch(/\p{Script=Han}/u);
  }
  pane.unmount();
});
