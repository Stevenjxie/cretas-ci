import { defineComponent, h, type Component } from 'vue';

/**
 * 不走 fixedBiRoute (不分黑湖 / 本系统) 的数据页，用它在路由层套上统一「问 AI」抽屉 (B525)。
 * 页面里只需 usePageAiContexts 交出图表摘要，不复制对话 UI。
 */
export function withPageAiChat(loadPage: () => Promise<{ default: Component }>) {
  return async () => {
    const [{ default: Page }, { default: Host }] = await Promise.all([
      loadPage(), import('@/views/smart-bi/components/analysis/PageAiChatHost.vue'),
    ]);
    return defineComponent({
      name: Page.name,
      setup(_, { attrs }) {
        return () => h(Host, null, { default: () => h(Page, attrs) });
      },
      inheritAttrs: false,
    });
  };
}
