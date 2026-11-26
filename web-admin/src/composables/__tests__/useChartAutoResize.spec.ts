/**
 * B484: 图在隐藏 tab 里初始化 (宽 0)，tab 显示后没人 resize => 图一直空白。
 * 守的行为: 容器从 0 宽变可见后，composable 对该图调用 resize；宽高已一致时不调用 (不循环)；仍然隐藏时不动。
 */
import { mount } from '@vue/test-utils';
import { defineComponent, h, nextTick, ref } from 'vue';
import { afterEach, describe, expect, it, vi } from 'vitest';

const hoisted = vi.hoisted(() => ({ instances: new Map<Element, unknown>() }));
vi.mock('echarts/core', () => ({
  getInstanceByDom: (el: Element) => hoisted.instances.get(el),
}));

import { resizeStaleCharts, useChartAutoResize } from '../useChartAutoResize';

function fakeChart(width: number, height: number) {
  const chart = {
    width,
    height,
    resize: vi.fn(() => {
      // 模拟 ECharts resize: 画布尺寸跟上容器
      chart.width = chartDom.clientWidth;
      chart.height = chartDom.clientHeight;
    }),
    getWidth: () => chart.width,
    getHeight: () => chart.height,
    isDisposed: () => false,
  };
  let chartDom: HTMLElement;
  return { chart, bind: (el: HTMLElement) => { chartDom = el; } };
}

function chartElement(size: { w: number; h: number }) {
  const el = document.createElement('div');
  el.setAttribute('_echarts_instance_', 'ec_1');
  Object.defineProperty(el, 'clientWidth', { get: () => size.w, configurable: true });
  Object.defineProperty(el, 'clientHeight', { get: () => size.h, configurable: true });
  return el;
}

const nextFrame = () => new Promise<void>((resolve) => requestAnimationFrame(() => resolve()));

afterEach(() => hoisted.instances.clear());

describe('resizeStaleCharts', () => {
  it('图画布宽 0、容器已有宽度 => resize 一次', () => {
    const size = { w: 640, h: 300 };
    const el = chartElement(size);
    const { chart, bind } = fakeChart(0, 300);
    bind(el);
    hoisted.instances.set(el, chart);
    const root = document.createElement('div');
    root.appendChild(el);

    expect(resizeStaleCharts(root)).toBe(1);
    expect(chart.resize).toHaveBeenCalledTimes(1);
    // 阴性对照: 尺寸已一致，再扫一次不再 resize
    expect(resizeStaleCharts(root)).toBe(0);
    expect(chart.resize).toHaveBeenCalledTimes(1);
  });

  it('容器仍然隐藏 (宽 0) 时不 resize', () => {
    const el = chartElement({ w: 0, h: 0 });
    const { chart, bind } = fakeChart(0, 0);
    bind(el);
    hoisted.instances.set(el, chart);
    const root = document.createElement('div');
    root.appendChild(el);
    expect(resizeStaleCharts(root)).toBe(0);
    expect(chart.resize).not.toHaveBeenCalled();
  });
});

describe('useChartAutoResize: 隐藏 tab 显示出来后补 resize', () => {
  it('子 tab 从 display:none 切到显示 => 该图被 resize；切换前没有', async () => {
    const size = { w: 0, h: 0 };
    const el = chartElement(size);
    const { chart, bind } = fakeChart(0, 0);
    bind(el);
    hoisted.instances.set(el, chart);

    const visible = ref(false);
    const Host = defineComponent({
      setup() {
        const root = ref<HTMLElement | null>(null);
        useChartAutoResize(root);
        return () => h('div', { ref: root }, [
          h('div', { class: 'pane', style: { display: visible.value ? '' : 'none' } }, [
            h('div', { ref: (node) => { if (node && !node.contains(el)) node.appendChild(el); } }),
          ]),
        ]);
      },
    });
    const wrapper = mount(Host, { attachTo: document.body });
    await nextTick();
    await nextFrame();
    expect(chart.resize).not.toHaveBeenCalled();

    size.w = 720;
    size.h = 320;
    visible.value = true;
    await nextTick();
    await new Promise((resolve) => setTimeout(resolve, 30));
    await nextFrame();

    expect(chart.resize).toHaveBeenCalledTimes(1);
    expect(chart.width).toBe(720);
    wrapper.unmount();
  });
});
