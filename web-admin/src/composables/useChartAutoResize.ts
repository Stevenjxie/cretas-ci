import { onBeforeUnmount, onMounted, type Ref } from 'vue'
// 直接取 echarts/core 的实例表 (与 @/utils/echarts 是同一个模块实例); 不引 @/utils/echarts,
// 因为它顶层加载 echarts-wordcloud, jsdom 下会 throw, 会让所有挂载经营分析 Hub 的单测一起挂。
import { getInstanceByDom } from 'echarts/core'

/**
 * 图表在隐藏的 tab / 子 tab 里初始化时容器宽度是 0，ECharts 就画出一张宽 0 的 canvas；
 * 之后 tab 显示出来，没有人再通知它 resize，图一直空白（B484 经营分析「财务→生产成本」）。
 *
 * 这里不让每张图各写一遍：对一个根容器下**所有** ECharts 实例做一次「宽高和容器不一致就 resize」的扫描，
 * 在子树 DOM 变化（tab 切换改 display/class、图被创建）、根容器尺寸变化、窗口缩放时触发。
 * 容器仍是 0 宽（还藏着）时不动；宽高已一致时不调用 resize（也就不会因为 ECharts 自己改 DOM 而循环）。
 */

/** 返回本次真正调用了 resize 的实例数。 */
export function resizeStaleCharts(root: ParentNode | null | undefined): number {
  if (!root) return 0
  let resized = 0
  root.querySelectorAll<HTMLElement>('[_echarts_instance_]').forEach((el) => {
    const instance = getInstanceByDom(el)
    if (!instance || instance.isDisposed?.()) return
    const width = el.clientWidth
    const height = el.clientHeight
    if (width <= 0 || height <= 0) return
    if (instance.getWidth() !== width || instance.getHeight() !== height) {
      instance.resize()
      resized += 1
    }
  })
  return resized
}

export function useChartAutoResize(rootRef: Ref<HTMLElement | null | undefined>) {
  let raf = 0
  let mutationObserver: MutationObserver | null = null
  let resizeObserver: ResizeObserver | null = null

  function schedule() {
    if (raf) return
    raf = requestAnimationFrame(() => {
      raf = 0
      resizeStaleCharts(rootRef.value)
    })
  }

  onMounted(() => {
    const root = rootRef.value
    if (root && typeof MutationObserver !== 'undefined') {
      mutationObserver = new MutationObserver(schedule)
      mutationObserver.observe(root, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ['style', 'class'],
      })
    }
    if (root && typeof ResizeObserver !== 'undefined') {
      resizeObserver = new ResizeObserver(schedule)
      resizeObserver.observe(root)
    }
    window.addEventListener('resize', schedule)
  })

  onBeforeUnmount(() => {
    mutationObserver?.disconnect()
    resizeObserver?.disconnect()
    window.removeEventListener('resize', schedule)
    if (raf) cancelAnimationFrame(raf)
    mutationObserver = null
    resizeObserver = null
    raf = 0
  })

  return { schedule }
}
