import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent, h, nextTick } from 'vue';
import { mount, type VueWrapper } from '@vue/test-utils';
import type { TourStep } from '../model';
import { useTourPlayer } from '../useTourPlayer';
import { clearTourProgress } from '../storage';
import { installTourFrameNetworkGuard } from '../frame';
import { tourPageSettled } from '../target';
import TourChartPoint from '@/views/demo-tour/TourChartPoint.vue';
import type echarts from '@/utils/echarts';

// Drives the real composable against a real (jsdom) iframe whose document plays the part
// of the preview page. Layout is mocked per element because jsdom has no layout engine.

type Api = ReturnType<typeof useTourPlayer>;
interface Rect { left: number; top: number; width: number; height: number }

const step = (id: string, overrides: Partial<TourStep>): TourStep => ({
  id, route: '/page', scene: 'scene', anchor: `${id}.anchor`, focus: `${id}.anchor`, kind: 'read', title: id, bubble: id, ...overrides,
});

let wrapper: VueWrapper | undefined;
let api: Api;
const rects = new Map<Element, () => Rect>();
const defaultRect: Rect = { left: 40, top: 40, width: 120, height: 30 };

function start(steps: TourStep[]): void {
  const Host = defineComponent({
    setup() {
      api = useTourPlayer(steps, key => key);
      return () => h('div', api.frameUrl.value
        ? [h('iframe', { key: api.frameKey.value, ref: api.frame, src: api.frameUrl.value })] : []);
    },
  });
  wrapper = mount(Host, { attachTo: document.body });
}

const frameWindow = () => api.frame.value!.contentWindow as Window & typeof globalThis;
const frameDoc = () => api.frame.value!.contentDocument!;

function layoutFrame(): void {
  const win = frameWindow();
  win.Element.prototype.getBoundingClientRect = function (this: Element) {
    const { left, top, width, height } = (rects.get(this) ?? (() => defaultRect))();
    return new DOMRect(left, top, width, height);
  };
  win.Element.prototype.scrollIntoView = vi.fn();
}

function boot(route: string, body: string): void {
  // jsdom gives a navigating iframe an empty document; a browser always has a root element.
  frameDoc().open();
  frameDoc().write('<!doctype html><html><body></body></html>');
  frameDoc().close();
  layoutFrame();
  frameDoc().body.innerHTML = body;
  frameDoc().documentElement.dataset.tourRoute = route;
}

const advance = (ms: number) => vi.advanceTimersByTimeAsync(ms);

async function runUntil(condition: () => boolean, limitMs = 20000): Promise<void> {
  for (let spent = 0; spent < limitMs && !condition(); spent += 50) await advance(50);
  expect(condition()).toBe(true);
}

beforeEach(() => {
  vi.useFakeTimers();
  window.matchMedia = vi.fn(() => ({ matches: false, addEventListener() {}, removeEventListener() {} })) as unknown as typeof window.matchMedia;
});

afterEach(() => {
  wrapper?.unmount();
  wrapper = undefined;
  rects.clear();
  clearTourProgress();
  vi.useRealTimers();
});

describe('cold start of the first step', () => {
  const create = step('plan-create', { route: '/production/plans', anchor: 'production.create', focus: 'production.create', kind: 'transition', action: { type: 'click' } });

  it('keeps showing the loading state while the preview frame is still booting, three times in a row', async () => {
    start([create]);
    await nextTick();
    for (let attempt = 1; attempt <= 3; attempt += 1) {
      // The frame needs far longer than the 8 s anchor wait to boot (bundle, permissions, chunk, data).
      await advance(14000);
      expect(api.phase.value, `attempt ${attempt} while booting`).toBe('loading');
      expect(api.failure.value).toBeUndefined();
      boot('/production/plans', '<button data-tour="production.create" data-tour-action="click">New plan</button>');
      await advance(200);
      expect(api.phase.value, `attempt ${attempt} after boot`).toBe('playing');
      if (attempt < 3) {
        void api.go(0, true);
        await nextTick();
        await nextTick();
        expect(api.phase.value).toBe('loading');
      }
    }
  });

  it('still reports a frame that never boots, and a missing anchor eight seconds after boot', async () => {
    start([create]);
    await nextTick();
    await advance(46000);
    expect(api.phase.value).toBe('error');
    expect(api.failure.value).toEqual({ kind: 'route' });

    void api.go(0, true);
    await nextTick();
    await nextTick();
    await advance(20000);
    boot('/production/plans', '<p>nothing here</p>');
    await advance(7000);
    expect(api.phase.value).toBe('loading');
    await advance(1500);
    expect(api.phase.value).toBe('error');
    expect(api.failure.value).toEqual({ kind: 'missing' });
  });
});

describe('step entered by a click on the previous step', () => {
  it('starts the anchor wait only once the frame shows the route of this step', async () => {
    const open = step('sales-order', { route: '/sales/shipments', anchor: 'sales.open-order', focus: 'sales.open-order', kind: 'transition', action: { type: 'click' } });
    const delivery = step('sales-delivery', { route: '/sales/orders/:id', anchor: 'sales.delivery-tab', focus: 'sales.delivery-tab', action: { type: 'click' } });
    start([open, delivery]);
    await nextTick();
    // Manual "next" rebuilds the frame and replays the scene from its first step.
    void api.go(1, true);
    await nextTick();
    await nextTick();
    boot('/sales/shipments', '<button data-tour="sales.open-order" data-tour-action="click">SO-1</button>');
    await advance(200);
    // The click opens the order detail: under load the route takes 6 s and the tabs 4 s more.
    await advance(6000);
    frameDoc().body.innerHTML = '<p>loading order</p>';
    frameDoc().documentElement.dataset.tourRoute = '/sales/orders/1d5e';
    await advance(4000);
    expect(api.failure.value).toBeUndefined();
    expect(api.phase.value).toBe('loading');
    frameDoc().body.innerHTML = '<div role="tablist"><span data-tour="sales.delivery-tab" data-tour-action="click">发货记录</span></div>';
    await advance(300);
    expect(api.failure.value).toBeUndefined();
    expect(api.phase.value).toBe('playing');
    expect(api.index.value).toBe(1);
  });

  it('still fails when the detail route shows but its anchor never appears', async () => {
    const open = step('sales-order', { route: '/sales/shipments', anchor: 'sales.open-order', focus: 'sales.open-order', kind: 'transition', action: { type: 'click' } });
    const delivery = step('sales-delivery', { route: '/sales/orders/:id', anchor: 'sales.delivery-tab', focus: 'sales.delivery-tab', action: { type: 'click' } });
    start([open, delivery]);
    await nextTick();
    void api.go(1, true);
    await nextTick();
    await nextTick();
    boot('/sales/shipments', '<button data-tour="sales.open-order" data-tour-action="click">SO-1</button>');
    await advance(200);
    frameDoc().body.innerHTML = '<p>order without tabs</p>';
    frameDoc().documentElement.dataset.tourRoute = '/sales/orders/1d5e';
    await advance(7500);
    expect(api.phase.value).toBe('loading');
    await advance(1000);
    expect(api.phase.value).toBe('error');
    expect(api.failure.value).toEqual({ kind: 'missing' });
  });
});

describe('target outside the visible area', () => {
  it('centers the analysis button even when it lies at the bottom of the frame', async () => {
    start([step('bi-analysis', { anchor: 'dashboard.analysis', focus: 'dashboard.analysis', dataAnchor: 'dashboard.insight', requiresData: true, action: { type: 'click' } })]);
    await nextTick();
    boot('/page', '<div data-tour="dashboard.insight" data-tour-data="ready"><button data-tour="dashboard.analysis" data-tour-action="click">展开更多</button></div>');
    const button = frameDoc().querySelector('button')!;
    await advance(300);
    expect(frameWindow().Element.prototype.scrollIntoView).toHaveBeenCalledWith(expect.objectContaining({ block: 'center' }));
    expect(api.focusBox.value).toBeDefined();
    expect(button.textContent).toContain('展开更多');
  });

  it('scrolls the trace node into view before it is highlighted, even after the graph moves it', async () => {
    const node = step('trace-node', { route: '/production/traceability', anchor: 'trace.node', focus: 'trace.node', action: { type: 'click' } });
    start([node]);
    await nextTick();
    boot('/production/traceability', '<div id="canvas" style="overflow:auto"><div data-tour="trace.node" data-tour-action="click">Node</div></div>');
    const canvas = frameDoc().getElementById('canvas')!;
    const target = frameDoc().querySelector('[data-tour="trace.node"]') as HTMLElement;
    // The canvas shows x 100..700; the node sits at graph x 1400 and moves with the canvas scroll.
    let scrollX = 0;
    let nodeX = 120; // before the graph is laid out the node still sits in the corner
    rects.set(canvas, () => ({ left: 100, top: 100, width: 600, height: 400 }));
    rects.set(target, () => ({ left: nodeX - scrollX, top: 200, width: 160, height: 80 }));
    (frameWindow().Element.prototype.scrollIntoView as ReturnType<typeof vi.fn>).mockImplementation(function (this: Element) {
      if (this === target) scrollX = nodeX - 320;
    });

    await advance(300);
    expect(api.phase.value).toBe('playing');
    // The graph finishes laying out and resets the scroll position: the node is now off screen.
    nodeX = 1400;
    scrollX = 0;
    await advance(300);

    const box = api.focusBox.value!;
    expect(box.x).toBeGreaterThanOrEqual(100);
    expect(box.x + box.width).toBeLessThanOrEqual(700);
    expect(api.focusVisible.value).toBe(true);
  });
});

describe('chart hover', () => {
  it('shows the chart tooltip when the pointer arrives and includes it in the highlight', async () => {
    start([step('bi-hover', { anchor: 'dashboard.chart', focus: 'dashboard.chart-point', action: { type: 'hover' } })]);
    await nextTick();
    boot('/page', '<div data-tour="dashboard.chart"><div id="point"></div><div class="tour-chart-tooltip">2026-08-09 1702</div></div>');
    const chart = { isDisposed: () => false, getOption: () => ({ series: [{ data: [10, 1702] }] }),
      convertToPixel: (_finder: unknown, point: number[]) => [point[0] * 20 + 40, 80], containPixel: () => true,
      on: vi.fn(), off: vi.fn(), dispatchAction: vi.fn() };
    const pointWrapper = mount(TourChartPoint, { props: { chart: chart as unknown as echarts.ECharts }, attachTo: frameDoc().getElementById('point')! });
    await nextTick();
    // Vue creates the component in the parent document before attaching it to the iframe.
    // jsdom has no layout, so give that adopted element the same geometry as the frame elements.
    pointWrapper.element.getBoundingClientRect = () => new DOMRect(60, 70, 18, 18);
    pointWrapper.element.scrollIntoView = vi.fn();
    const tooltip = frameDoc().querySelector('.tour-chart-tooltip')!;
    rects.set(tooltip, () => ({ left: 200, top: 40, width: 180, height: 80 }));
    await runUntil(() => api.arrived.value);
    expect(chart.dispatchAction).toHaveBeenCalledWith({ type: 'showTip', seriesIndex: 0, dataIndex: 1 });
    await advance(50);
    expect(api.focusBox.value!.x + api.focusBox.value!.width).toBeGreaterThanOrEqual(380);
    pointWrapper.unmount();
  });
});

describe('transition that reloads data', () => {
  const steps = [
    step('bi-period', { route: '/smart-bi/dashboard', anchor: 'dashboard.period', focus: 'dashboard.period', kind: 'transition', action: { type: 'click' } }),
    step('bi-hover', { route: '/smart-bi/dashboard', anchor: 'dashboard.region', focus: 'dashboard.region' }),
  ];

  it('holds on the clicked step until the refreshed data is on the page', async () => {
    start(steps);
    await nextTick();
    boot('/smart-bi/dashboard', '<button data-tour="dashboard.period" data-tour-action="click" data-tour-data="ready">本月</button><div data-tour="dashboard.region">179.8万</div>');
    const button = frameDoc().querySelector('button')!;
    const region = frameDoc().querySelector('[data-tour="dashboard.region"]')!;
    let clicks = 0;
    button.addEventListener('click', () => {
      clicks += 1;
      button.dataset.tourData = 'loading';
      setTimeout(() => {
        region.textContent = '12.3万';
        button.dataset.tourData = 'ready';
      }, 6000);
    });

    await runUntil(() => clicks === 1);
    // 4 s after the click the old holding window (2.5 s) has passed but the page still shows the year total.
    await advance(4000);
    expect(region.textContent).toBe('179.8万');
    expect(api.index.value).toBe(0);
    expect(api.holding.value).toBe(false);

    await runUntil(() => region.textContent === '12.3万');
    expect(api.index.value).toBe(0);
    await advance(300);
    expect(api.holding.value).toBe(true);
    await runUntil(() => api.index.value === 1);
    expect(region.textContent).toBe('12.3万');
  });

  it('waits for in-flight requests too, and gives up on a request that never finishes', async () => {
    start(steps);
    await nextTick();
    boot('/smart-bi/dashboard', '<button data-tour="dashboard.period" data-tour-action="click">本月</button><div data-tour="dashboard.region">x</div>');
    const button = frameDoc().querySelector('button')!;
    let clicks = 0;
    button.addEventListener('click', () => {
      clicks += 1;
      frameDoc().documentElement.dataset.tourPending = '1';
    });
    await runUntil(() => clicks === 1);
    await advance(10000);
    expect(api.holding.value).toBe(false);
    await advance(6000);
    expect(api.holding.value).toBe(true);
  });

  it('waits for the reload when the transition is replayed on a fresh frame (manual next)', async () => {
    const replay = [
      steps[0],
      step('bi-hover', { route: '/smart-bi/dashboard', anchor: 'dashboard.region', focus: 'dashboard.region', dataAnchor: 'dashboard.period', requiresData: true }),
    ];
    start(replay);
    await nextTick();
    // Manual next rebuilds the frame and replays the scene from its first step.
    void api.go(1, true);
    await nextTick();
    await nextTick();
    // The default period has no data; the click reloads asynchronously.
    boot('/smart-bi/dashboard', '<button data-tour="dashboard.period" data-tour-action="click" data-tour-data="empty">近 12 个月</button><div data-tour="dashboard.region">-</div>');
    const button = frameDoc().querySelector('button')!;
    let clicks = 0;
    button.addEventListener('click', () => {
      clicks += 1;
      setTimeout(() => { button.dataset.tourData = 'loading'; }, 100);
      setTimeout(() => { button.dataset.tourData = 'ready'; }, 3000);
    });
    await runUntil(() => clicks === 1);
    await runUntil(() => api.phase.value === 'playing');
    expect(api.index.value).toBe(1);
    expect(api.denied.value.has('bi-hover')).toBe(false);
  });
});

describe('settled page and request tracking', () => {
  it('is settled only without loading markers and pending requests', () => {
    document.body.innerHTML = '<div data-tour-data="ready"></div>';
    expect(tourPageSettled(document)).toBe(true);
    document.body.innerHTML = '<div data-tour-data="loading"></div>';
    expect(tourPageSettled(document)).toBe(false);
    document.body.innerHTML = '';
    document.documentElement.dataset.tourPending = '2';
    expect(tourPageSettled(document)).toBe(false);
    delete document.documentElement.dataset.tourPending;
    expect(tourPageSettled(document)).toBe(true);
  });

  it('counts a read-only preview fetch from start to finish', async () => {
    const originalFetch = window.fetch;
    const { open, send } = XMLHttpRequest.prototype;
    const beacon = navigator.sendBeacon;
    let release!: () => void;
    window.fetch = vi.fn(() => new Promise<Response>(resolve => { release = () => resolve(new Response('{}')); }));
    try {
      installTourFrameNetworkGuard();
      const request = window.fetch('/api/mobile/F/smart-bi/dashboard/executive/custom');
      expect(document.documentElement.dataset.tourPending).toBe('1');
      release();
      await request;
      expect(document.documentElement.dataset.tourPending).toBe('0');
    } finally {
      window.fetch = originalFetch;
      Object.assign(XMLHttpRequest.prototype, { open, send });
      navigator.sendBeacon = beacon;
      delete document.documentElement.dataset.tourPending;
    }
  });
});
