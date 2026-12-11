/**
 * B525 数据页统一「问 AI」抽屉：三类页面各验一次「按钮出不出 / 抽屉打不打得开 / 面板拿到的是不是本页上下文」。
 *   1. 单页 (fixedBiRoute 本系统分支 → FixedBiSourcePage 里的 PageAiChatHost)
 *   2. 多页签容器 (生产分析：PageAiScope 只放行当前页签)
 *   3. 不走 fixedBiRoute 的页 (withPageAiChat 路由包装)
 * 外加阴性对照：没有页面登记 → 不出按钮；经营分析自带抽屉 (providePageAiScope(false)) → 内嵌子页不再冒出第二个入口；
 * 黑湖固定看板分支 → 不挂。面板打桩 (对话行为有自己的 spec)，只看 props。
 */
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils';
import { afterEach, describe, expect, it, vi } from 'vitest';
import ElementPlus from 'element-plus';
import { defineComponent, h, nextTick, ref, shallowRef, type PropType } from 'vue';
import type { AnalysisChartContext } from '../analysisBullets';

const hoisted = vi.hoisted(() => ({
  auth: { factoryId: 'F006', isFactoryViewReadOnly: false, factoryType: 'FOOD' } as Record<string, unknown>,
  panelProps: [] as Array<{ factoryId: string; pageTitle: string; contexts: AnalysisChartContext[] }>,
}));

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => hoisted.auth }));
vi.mock('../AnalysisChatPanel.vue', async () => {
  const { defineComponent: dc, h: hh } = await import('vue');
  return {
    default: dc({
      name: 'AnalysisChatPanel',
      props: { factoryId: String, pageTitle: String, contexts: Array },
      setup(props) {
        return () => {
          hoisted.panelProps.push({
            factoryId: props.factoryId as string,
            pageTitle: props.pageTitle as string,
            contexts: props.contexts as AnalysisChartContext[],
          });
          return hh('div', { class: 'acp-panel', 'data-testid': 'stub-panel' },
            `${props.pageTitle}|${(props.contexts as AnalysisChartContext[]).map((c) => `${c.key}=${c.dataSummary}`).join(',')}`);
        };
      },
    }),
  };
});

import PageAiChatHost from '../PageAiChatHost.vue';
import PageAiScope from '../PageAiScope.vue';
import { providePageAiScope, summarizeRows, usePageAiContexts } from '../pageAiChat';
import { withPageAiChat } from '@/router/withPageAiChat';

/** 模拟一个数据页：只调 usePageAiContexts，不自己画任何对话 UI。 */
const DataPage = defineComponent({
  props: { title: { type: String, required: true }, summary: { type: Object as PropType<{ value: string }>, required: true } },
  setup(props) {
    usePageAiContexts(() => props.title, () => [{ key: 'main', title: `${props.title}图`, dataSummary: props.summary.value, dataScope: '2026-11-01 至 2026-11-28' }]);
    return () => h('div', { class: 'data-page' }, props.title);
  },
});

let w: VueWrapper | null = null;
afterEach(() => {
  w?.unmount();
  w = null;
  hoisted.panelProps.length = 0;
  hoisted.auth.factoryId = 'F006';
  document.body.innerHTML = '';
});

const toggle = () => document.body.querySelector<HTMLButtonElement>('[data-testid="page-ai-toggle"]');
const panelText = () => document.body.querySelector('[data-testid="stub-panel"]')?.textContent ?? null;
const lastPanel = () => hoisted.panelProps[hoisted.panelProps.length - 1];

async function openDrawer() {
  toggle()!.click();
  await flushPromises();
  await nextTick();
}

describe('单页：数据页登记上下文 → 浮动「问 AI」→ 抽屉里是本页数据', () => {
  it('打开前不渲染面板；点开后面板拿到本页标题、上下文和工厂', async () => {
    const summary = ref('产出 1200kg');
    w = mount(PageAiChatHost, {
      slots: { default: () => h(DataPage, { title: '成本差异', summary }) },
      global: { plugins: [ElementPlus] },
      attachTo: document.body,
    });
    await flushPromises();
    expect(toggle()).not.toBeNull();
    expect(toggle()!.textContent).toContain('问 AI');
    expect(panelText()).toBeNull();

    await openDrawer();
    expect(lastPanel().factoryId).toBe('F006');
    expect(lastPanel().pageTitle).toBe('成本差异');
    expect(lastPanel().contexts).toEqual([{ key: 'main', title: '成本差异图', dataSummary: '产出 1200kg', dataScope: '2026-11-01 至 2026-11-28' }]);

    // 页面数据变了，面板跟着拿到新数字 (不缓存旧摘要)
    summary.value = '产出 1500kg';
    await nextTick();
    expect(panelText()).toContain('main=产出 1500kg');
  });

  it('阴性：页面没登记上下文 → 不出按钮', async () => {
    w = mount(PageAiChatHost, { slots: { default: () => h('div', 'plain list') }, global: { plugins: [ElementPlus] }, attachTo: document.body });
    await flushPromises();
    expect(toggle()).toBeNull();
  });

  it('阴性：没有工厂 (平台身份未进厂) → 不出按钮', async () => {
    hoisted.auth.factoryId = '';
    w = mount(PageAiChatHost, {
      slots: { default: () => h(DataPage, { title: 'X', summary: ref('1') }) },
      global: { plugins: [ElementPlus] }, attachTo: document.body,
    });
    await flushPromises();
    expect(toggle()).toBeNull();
  });

  it('阴性：经营分析这类自带抽屉的容器 providePageAiScope(false) → 内嵌子页不冒第二个入口', async () => {
    const SelfChatHub = defineComponent({
      setup() {
        providePageAiScope(false);
        return () => h(DataPage, { title: '经营指标', summary: ref('达成率 92%') });
      },
    });
    w = mount(PageAiChatHost, { slots: { default: () => h(SelfChatHub) }, global: { plugins: [ElementPlus] }, attachTo: document.body });
    await flushPromises();
    expect(toggle()).toBeNull();
  });

  it('没有外层抽屉时 usePageAiContexts 静默不做事 (页面单独嵌在别处不报错)', () => {
    w = mount(DataPage, { props: { title: 'X', summary: ref('1') } });
    expect(w.text()).toBe('X');
  });
});

describe('多页签容器 (生产分析)：只把当前页签的上下文交给 AI', () => {
  const Hub = defineComponent({
    props: { tab: { type: String, required: true } },
    setup(props) {
      return () => [
        h(PageAiScope, { active: props.tab === 'a' }, () => h(DataPage, { title: '生产数据分析', summary: ref('A 产品 300kg') })),
        h(PageAiScope, { active: props.tab === 'b' }, () => h(DataPage, { title: 'BOM 达成率', summary: ref('达成 87%') })),
      ];
    },
  });

  it('切页签 → 面板换成新页签的标题和数字', async () => {
    const tab = ref('a');
    w = mount(PageAiChatHost, {
      slots: { default: () => h(Hub, { tab: tab.value }) },
      global: { plugins: [ElementPlus] }, attachTo: document.body,
    });
    await flushPromises();
    await openDrawer();
    expect(lastPanel().pageTitle).toBe('生产数据分析');
    expect(lastPanel().contexts.map((c) => c.dataSummary)).toEqual(['A 产品 300kg']);

    tab.value = 'b';
    await flushPromises();
    expect(lastPanel().pageTitle).toBe('BOM 达成率');
    expect(lastPanel().contexts.map((c) => c.dataSummary)).toEqual(['达成 87%']);
    expect(panelText()).not.toContain('300kg');
  });
});

describe('不走 fixedBiRoute 的页：withPageAiChat 路由包装', () => {
  it('路由组件解析后外层带抽屉，页面登记的上下文进面板', async () => {
    const loader = withPageAiChat(async () => ({ default: defineComponent({
      name: 'ExternalSoftwarePage',
      setup() {
        usePageAiContexts('外部软件对照', [{ key: 'diff', title: '报工对照', dataSummary: '差异 3 单' }]);
        return () => h('div', { class: 'ext' }, 'ext');
      },
    }) }));
    const Routed = (await loader()) as ReturnType<typeof defineComponent>;
    w = mount(Routed, { global: { plugins: [ElementPlus] }, attachTo: document.body });
    await flushPromises();
    expect(w.find('.ext').exists()).toBe(true);
    await openDrawer();
    expect(lastPanel().pageTitle).toBe('外部软件对照');
    expect(lastPanel().contexts[0].dataSummary).toBe('差异 3 单');
  });
});

describe('summarizeRows', () => {
  it('超过上限时如实写出总条数', () => {
    expect(summarizeRows([1, 2, 3], (n) => `x${n}`, 2)).toBe('x1；x2；…共 3 条，仅列前 2 条');
    expect(summarizeRows([], String)).toBe('');
    expect(summarizeRows(null, String)).toBe('');
  });
});

describe('FixedBiSourcePage：本系统分支挂通用抽屉，黑湖看板分支不挂通用抽屉 (按钮由看板自己登记，见 blacklakePageAi.mount.spec)', () => {
  it('native → 有按钮且拿到页面上下文；blacklake 且看板没登记 → 没有', async () => {
    const sourceState = ref<'pending' | 'blacklake' | 'native' | 'failed'>('native');
    vi.doMock('@/composables/useFixedBiSource', () => ({
      explicitNativeBiSource: Symbol('explicitNativeBiSource'),
      useFixedBiSource: () => ({ state: sourceState, overview: shallowRef(null), period: ref(['2026-11-01', '2026-11-26']), reload: vi.fn() }),
    }));
    vi.doMock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canAccessSmartBI: () => true }) }));
    vi.doMock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({ replace: vi.fn() }) }));
    vi.doMock('@/views/smart-bi/BlacklakeFixedBoard.vue', () => ({ default: { name: 'BlacklakeFixedBoard', render: () => h('div', { class: 'test-board' }) } }));
    const { default: SourcePage } = await import('@/views/smart-bi/FixedBiSourcePage.vue');

    w = mount(SourcePage, {
      props: { page: 'costVariance' },
      slots: { default: () => h(DataPage, { title: '成本差异', summary: ref('差异 -2.3%') }) },
      global: { plugins: [ElementPlus] }, attachTo: document.body,
    });
    await flushPromises();
    await openDrawer();
    expect(lastPanel().contexts[0].dataSummary).toBe('差异 -2.3%');
    w.unmount();
    document.body.innerHTML = '';

    sourceState.value = 'blacklake';
    w = mount(SourcePage, {
      props: { page: 'costVariance' },
      slots: { default: () => h(DataPage, { title: '成本差异', summary: ref('x') }) },
      global: { plugins: [ElementPlus] }, attachTo: document.body,
    });
    await flushPromises();
    expect(document.body.querySelector('.test-board')).not.toBeNull();
    expect(toggle()).toBeNull();
  });
});
