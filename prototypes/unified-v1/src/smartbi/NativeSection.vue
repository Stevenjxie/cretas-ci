<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'

const props = defineProps<{ source: string; label: string; params: URLSearchParams; frame?: boolean }>()
const emit = defineEmits<{ metrics: [Document]; warnings: [number | null] }>()
const height = ref(360)
const phase = ref('正在读取…')
let resize: ResizeObserver | undefined
let mutations: MutationObserver | undefined
let timer: number | undefined
const src = computed(() => {
  const url = new URL(props.source, location.origin)
  for (const [key, value] of props.params) {
    if (!['ws', 'account', 'tab', 'section', 'focus', 'sub'].includes(key) && !url.searchParams.has(key)) {
      url.searchParams.set(key, value)
    }
  }
  if (props.frame) {
    const physical = new URL('/__unified/lsm/index.html', location.origin)
    physical.searchParams.set('biEmbed', '1')
    const session = url.searchParams.get('acceptanceSession')
    if (session) physical.searchParams.set('acceptanceSession', session)
    const costView = url.searchParams.get('costView')
    if (costView) physical.searchParams.set('costView', costView)
    const costAttention = url.searchParams.get('costAttention')
    if (costAttention) physical.searchParams.set('costAttention', costAttention)
    if (props.params.get('account') === 'lsm_trial') physical.searchParams.set('biReadOnly', '1')
    physical.hash = url.pathname + url.search
    return physical.href
  }
  url.searchParams.set('__smartbiEmbed', '1')
  return url.href
})
function cleanup() {
  resize?.disconnect()
  resize = undefined
  mutations?.disconnect()
  mutations = undefined
  window.clearTimeout(timer)
}
function loaded(event: Event) {
  cleanup()
  const iframe = event.target as HTMLIFrameElement
  const doc = iframe.contentDocument
  if (!doc) {
    phase.value = '无法读取此模块的本机原型页面。'
    return
  }
  function inspect() {
    const path = doc?.location?.pathname
    if (path === '/login' || path === '/404') {
      phase.value = path === '/login'
        ? '请从味美本机原型入口打开工作区后重试。'
        : '无数据 · 当前编译版原型没有接入此模块。'
      return
    }
    const content = doc?.querySelector<HTMLElement>(props.frame ? '.lsm-main' : '.app-content')
    const visible = (node: Element) => node.getClientRects().length > 0
    if (!content || !content.textContent?.trim()) return
    const outerTabs = path === '/smart-bi/analysis-hub' ? ['tab-sales', 'tab-trend', 'tab-kpi', 'tab-factory']
      : path === '/production/analysis-query' ? ['tab-bom-achievement', 'tab-process-io', 'tab-labor-efficiency'] : []
    for (const id of outerTabs) {
      doc?.getElementById(id)?.closest('.el-tabs__header')?.setAttribute('data-smartbi-replaced-tabs', '')
    }
    const empty = [...content.querySelectorAll('.el-empty__description, .el-table__empty-text')].find(visible)
    const hasData = [...content.querySelectorAll('canvas, .echarts, .el-table__row, .kpi-value, .stat-value')].some(visible)
    const loading = [...content.querySelectorAll('.el-skeleton, .el-loading-mask')].some(visible)
    phase.value = empty && !hasData && !loading ? '无数据 · ' + (empty.textContent?.trim() || '当前来源没有返回记录。') : ''
    const measured = Math.max(240, Math.ceil(content.getBoundingClientRect().height + 16))
    if (Math.abs(measured - height.value) > 1) height.value = measured
    const warnings = [...content.querySelectorAll('.el-alert--warning')].filter(visible)
    emit('warnings', phase.value ? null : warnings.length)
    emit('metrics', doc as Document)
    if (!resize) {
      resize = new ResizeObserver(inspect)
      resize.observe(content)
    }
  }
  inspect()
  mutations = new MutationObserver(inspect)
  if (doc.body) mutations.observe(doc.body, { childList: true, subtree: true, characterData: true })
  timer = window.setTimeout(() => {
    if (phase.value === '正在读取…') phase.value = '无数据 · 本机原型未返回此模块的内容。'
  }, 8000)
}
onBeforeUnmount(cleanup)
</script>

<template>
  <div class="bi-native">
    <p v-if="phase" class="bi-native-status" role="status">{{ phase }}</p>
    <iframe :title="label" :src="src" :style="{ height: height + 'px' }" @load="loaded" />
  </div>
</template>

<style scoped>
.bi-native iframe { width: 100%; border: 0; display: block; }
.bi-native-status { padding: 12px 16px; color: var(--cs-muted); }
</style>
