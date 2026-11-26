import { defineComponent, h, type Component } from 'vue';
import type { FixedBiModule } from '@/views/smart-bi/blacklakeFixedBi';

type Page = FixedBiModule | 'business' | 'productionHub';

export function fixedBiRoute(loadNative: () => Promise<{ default: Component }>, page: Page) {
  return async () => {
    const [{ default: Native }, { default: SourcePage }] = await Promise.all([
      loadNative(), import('@/views/smart-bi/FixedBiSourcePage.vue'),
    ]);
    return defineComponent({
      name: Native.name,
      setup(_, { attrs }) {
        return () => h(SourcePage, { page }, { default: () => h(Native, attrs) });
      },
      inheritAttrs: false,
    });
  };
}
