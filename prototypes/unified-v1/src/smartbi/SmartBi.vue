<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import UApp from '@nuxt/ui/components/App.vue'
import UButton from '@nuxt/ui/components/Button.vue'
import UCard from '@nuxt/ui/components/Card.vue'
import NativeSection from './NativeSection.vue'
import nav from './navigation.json'
import { load, rowId, rs, S, setCurrent } from '../frame/store'
import { signals, type CostProduct } from '../cost/cost-review'
import { progress } from '../production/progress'
import { bjDay, bjToday } from '../production/time'
import '../collab/e.css'

const Finance = defineAsyncComponent(() => import('../home/FinanceLsm.vue'))
const Reports = defineAsyncComponent(() => import('../home/AiReports.vue'))
const Production = defineAsyncComponent(() => import('../production/ProductionAnalysis.vue'))
const PriceTrend = defineAsyncComponent(() => import('../supply/LsmGapPage.vue'))
const Quality = defineAsyncComponent(() => import('../quality/QualityDefects.vue'))
const Reconcile = defineAsyncComponent(() => import('../home/ReconcileHub.vue'))
const RecordDetail = defineAsyncComponent(() => import('../production/RecordDetail.vue'))
const AiFloat = defineAsyncComponent(() => import('../frame/AiFloat.vue'))
const [overview, production, inventory, business, ask, management] = nav.entries
const address = ref(new URL(location.href))
const params = computed(() => address.value.searchParams)
const workspaceKey = 'cretas-unified-workspace'
function rememberedWorkspace() {
  try { return localStorage.getItem(workspaceKey) === 'lsm' ? 'lsm' : 'ydwm' } catch { return 'ydwm' }
}
const trialKey = 'cretas-unified-smartbi-account'
function rememberedTrial() {
  try { return sessionStorage.getItem(trialKey) === 'lsm_trial' } catch { return false }
}
const trial = computed(() => params.value.get('account') === 'lsm_trial' ||
  (!params.value.has('account') && rememberedTrial()))
const ws = computed(() => trial.value || params.value.get('ws') === 'lsm' ||
  (!params.value.has('ws') && rememberedWorkspace() === 'lsm') ? 'lsm' : 'ydwm')
const path = computed(() => address.value.pathname)
const tools = computed(() => nav.tools.filter(tool => !trial.value || tool.trial))
const tool = computed(() => nav.tools.find(x => x.path === path.value))
const section = computed(() => tool.value ? management.path : path.value)
const expanded = ref(false)
const warningOpen = ref(false)
const subject = ref('')
const allTabs = [...nav.production, ...nav.cost]
const tabs = computed(() => section.value === production.path ? allTabs : nav.business)
const activeTab = computed(() => tabs.value.find(x => x.id === params.value.get('tab')) || tabs.value[0])
const scopeRows = computed(() => rs('project').filter(row => rowId(row)))
const usefulS = computed(() => !!S.source || !!S.error)
const lsmMissing: Record<string, string> = {
  'bom-achievement': '黑湖本机快照没有可对应到报工的 BOM 标准用量与实耗对照。',
  'process-io': '本机原型尚未接入黑湖工序投入产出分析。',
  'labor-efficiency': '黑湖本机快照缺少人效分析所需的完整人员工时。',
  sales: '黑湖本机快照未接入销售分析所需的指标来源。',
  trend: '本机原型未接入经营趋势指标来源。',
  kpi: '本机原型未同步此指标看板的来源。'
}
const toolMissing: Record<string, string> = {
  '/smart-bi/upload': '六膳门原型未接入文件导入工作区。',
  '/smart-bi/query-templates': '六膳门原型未同步 SmartBI 查询模板。',
  '/smart-bi/data-completeness': '未同步六膳门的 SmartBI 数据完整度检查结果。',
  '/smart-bi/mapping-review': '未同步六膳门的字段映射复核队列。',
  '/smart-bi/food-kb-feedback': '本机原型未接入知识库反馈队列。'
}
const nativeTab = computed(() => {
  if (params.value.get('section') === 'factory' && activeTab.value.id === 'kpi') {
    return '/smart-bi/analysis-hub?tab=factory';
  }
  if (params.value.get('section') === 'workshop-report' && activeTab.value.id === 'data-analysis') {
    return '/production/analysis-query?tab=workshop-report'
  }
  if (params.value.get('section') === 'yield-cost' && activeTab.value.id === 'cost-summary') {
    return '/production/analysis-query?tab=yield-cost'
  }
  if (params.value.get('section') === 'analysis' && activeTab.value.id === 'finance') {
    return activeTab.value.native + '&section=analysis'
  }
  return activeTab.value.native
})
const costFrames: Record<string, string> = {
  'cost-exceptions': '/lsm/cost?costView=alerts',
  'cost-variance': '/lsm/cost?costView=products&costAttention=difference',
  'cost-summary': '/lsm/cost?costView=products'
}
const costFrame = computed(() => costFrames[activeTab.value.id])
const questionSource = computed(() => params.value.get('tab') === 'query' ? '/smart-bi/analysis?tab=query' : '/smart-bi/analysis')
const nativeMetrics = [
  { label: '经营驾驶舱', source: '/smart-bi/dashboard' },
  { label: '分析概览', source: '/analytics/overview' },
  { label: '经营指标', source: '/analytics/indicators' }
]
const warningGroups = [
  ...allTabs.map(t => ({ id: t.id, label: t.label, path: production.path, tab: t.id, source: t.native })),
  { id: 'inventory', label: '进销存与物料', path: inventory.path, tab: undefined, source: '/analytics/supply-chain' },
  ...nav.business.map(t => ({ id: t.id, label: t.label, path: business.path, tab: t.id, source: t.native }))
]
type Reminder = { id: string; rule: string; title: string; status: string }
type Warning = { id: string; title: string }
const warnings = ref<Record<string, Warning[]>>({})
const nativeCounts = ref<Record<string, number | null>>({})
const countKey = computed(() => warningGroups.find(x => x.path === section.value &&
  (!x.tab || x.tab === activeTab.value.id))?.id)
const scheduleWarnings = computed(() => {
  if (!S.source || !rs('project').length) return undefined
  const day = bjDay(S.source.checkedAt) || bjToday()
  return rs('project').flatMap(row => {
    const state = progress({
      planned: row.planAmount, done: row.numberofGoodProducts, start: row.planStartTime, end: row.planEndTime,
      finished: String(row.status) === '20', cancelled: String(row.status) === '30',
      now: Date.parse(day + 'T12:00:00+08:00')
    })
    return state.schedule === 'overdue' ? [{ id: rowId(row), title: String(row.projectCode) + ' · 已超期' }] : []
  })
})
const recordsFor = (id: string) => id === 'data-analysis' ? scheduleWarnings.value : warnings.value[id]
const activeWarnings = computed(() => countKey.value ? recordsFor(countKey.value) : undefined)
const warningCount = (id: string) => {
  const known = recordsFor(id)?.length
  const native = nativeCounts.value[id]
  return known == null && native == null ? null : (known ?? 0) + (native ?? 0)
}
let warningGeneration = 0

function href(to: string, tab?: string) {
  const query = new URLSearchParams()
  query.set('ws', ws.value)
  if (trial.value) query.set('account', 'lsm_trial')
  const session = params.value.get('acceptanceSession')
  if (session) query.set('acceptanceSession', session)
  if (tab) query.set('tab', tab)
  return to + '?' + query.toString()
}
function refreshAddress() { address.value = new URL(location.href) }
function openFinance() { location.assign(href(business.path, 'finance')) }
function switchTab(tab: string) {
  const target = new URL(location.href)
  target.searchParams.set('tab', tab)
  for (const key of ['section', 'sub', 'focus']) target.searchParams.delete(key)
  if (target.href !== location.href) history.pushState(null, '', target)
  refreshAddress()
}
function selectWorkspace(event: Event) {
  const value = (event.currentTarget as HTMLSelectElement).value
  try {
    if (value === 'lsm_trial') sessionStorage.setItem(trialKey, value)
    else {
      sessionStorage.removeItem(trialKey)
      localStorage.setItem(workspaceKey, value)
    }
  } catch { /* The URL also carries the selected identity. */ }
  const target = new URL(overview.path, location.origin)
  target.searchParams.set('ws', value === 'ydwm' ? 'ydwm' : 'lsm')
  if (value === 'lsm_trial') target.searchParams.set('account', value)
  const session = params.value.get('acceptanceSession')
  if (session) target.searchParams.set('acceptanceSession', session)
  location.assign(target)
}
function activateSubject() {
  setCurrent({ kind: 'project', id: subject.value }, '数据问答')
  if (S.current) S.aiOpen = true
}
function moveTab(event: KeyboardEvent) {
  const index = tabs.value.findIndex(t => t.id === activeTab.value.id)
  const last = tabs.value.length - 1
  const next = { ArrowLeft: (index + last) % (last + 1), ArrowRight: (index + 1) % (last + 1), Home: 0, End: last }[event.key]
  if (next === undefined) return
  event.preventDefault()
  const id = tabs.value[next].id
  switchTab(id)
  nextTick(() => document.getElementById('bi-tab-' + id)?.focus())
}
async function readWarnings() {
  const generation = ++warningGeneration
  const result: Record<string, Warning[]> = {}
  const query = new URLSearchParams({ ws: ws.value })
  const session = params.value.get('acceptanceSession')
  if (session) query.set('acceptanceSession', session)
  const jobs = [fetch('/__unified/e/api/rules?' + query).then(async response => {
    const body = await response.json()
    if (!response.ok || !body.success || !Array.isArray(body.data.reminders)) return
    const open = (body.data.reminders as Reminder[]).filter(r => r.status === 'open')
    result.quality = open.filter(r => ['INSPECTION_FAIL', 'FIRST_CHECK_PENDING'].includes(r.rule))
  })]
  if (ws.value === 'lsm') {
    jobs.push(fetch('/__lsm/product-cost', { headers: session ? { 'x-acceptance-session': session } : {} }).then(async response => {
      const body = await response.json()
      if (response.ok && body.success && Array.isArray(body.data.products) && body.data.products.length) {
        result['cost-exceptions'] = signals(body.data.products as CostProduct[]).map(x => ({ id: x.id, title: x.title }))
      }
    }))
    jobs.push(fetch('/__unified/d/lsm-finance').then(async response => {
      const body = await response.json()
      if (response.ok && body.success && Array.isArray(body.data.receivables)) {
        result.finance = (body.data.receivables as { no: string; overdue: boolean; pending: number | null }[])
          .filter(x => x.overdue && (x.pending ?? 0) > 0)
          .map(x => ({ id: x.no, title: '逾期未收 · ' + x.no }))
      }
    }))
  }
  await Promise.allSettled(jobs)
  if (generation === warningGeneration) warnings.value = result
}

const metricDocs = new Map<string, Document>()
function dedupeMetrics(label: string, doc: Document) {
  metricDocs.set(label, doc)
  const seen = new Set<string>()
  for (const item of nativeMetrics) {
    metricDocs.get(item.label)?.querySelectorAll<HTMLElement>('.stat-label, .kpi-label, .metric-label').forEach(name => {
      const card = name.closest<HTMLElement>('.stat-card, .kpi-card, .metric-card')
      const value = card?.querySelector('.stat-value, .kpi-value, .metric-value')?.textContent?.trim()
      if (!card || !value) return
      const key = name.textContent?.trim() + '|' + value
      card.toggleAttribute('data-smartbi-duplicate', seen.has(key))
      seen.add(key)
    })
  }
}
function reportReady() {
  const target = params.value.get('focus') || params.value.get('section')
  const allowed = ['report', 'warnings', 'material-price', 'inventory']
  if (target && allowed.includes(target)) document.getElementById(target)?.scrollIntoView()
}
watch([path, activeTab], () => nextTick(reportReady))
onMounted(async () => {
  window.addEventListener('popstate', refreshAddress)
  try { if (trial.value) sessionStorage.setItem(trialKey, 'lsm_trial') } catch { /* URL identity remains available. */ }
  document.title = (tool.value?.label || nav.entries.find(x => x.path === section.value)?.label || 'SmartBI') + ' · SmartBI'
  expanded.value = section.value === management.path
  warningOpen.value = params.value.get('focus') === 'warnings'
  S.path = path.value
  S.query = new URLSearchParams(params.value)
  S.query.set('ws', ws.value)
  if (ws.value === 'lsm') void load().then(() => nextTick(reportReady))
  void readWarnings()
  await nextTick()
  reportReady()
})
onBeforeUnmount(() => window.removeEventListener('popstate', refreshAddress))
</script>

<template>
  <UApp>
    <div class="bi-layout">
      <aside class="bi-sidebar">
        <header class="bi-brand">SmartBI</header>
        <nav aria-label="SmartBI 主菜单" class="bi-nav">
          <p class="bi-group-label">数据与分析</p>
          <template v-for="entry in nav.entries" :key="entry.path">
            <a v-if="entry.path !== management.path" class="bi-menu-item" :href="href(entry.path)"
              :aria-current="section === entry.path ? 'page' : undefined">{{ entry.label }}</a>
            <template v-else>
              <button class="bi-menu-item bi-expand" :class="{ 'bi-current': section === management.path }"
                :aria-expanded="expanded" aria-controls="bi-tools" @click="expanded = !expanded">
                {{ entry.label }}<span aria-hidden="true">{{ expanded ? '▴' : '▾' }}</span>
              </button>
              <ul v-show="expanded" id="bi-tools">
                <li v-for="item in tools" :key="item.path">
                  <a class="bi-tool" :href="href(item.path)" :aria-current="path === item.path ? 'page' : undefined">{{ item.label }}</a>
                </li>
              </ul>
            </template>
          </template>
        </nav>
        <a v-if="!trial" class="bi-workspace-link" :href="ws === 'lsm' ? '/dashboard#lsm:/g/today' : '/open'">返回工作区</a>
      </aside>

      <div class="bi-main">
        <header class="bi-top">
          <span>{{ ws === 'lsm' ? '六膳门' : '味美' }}工作区</span>
          <label>原型身份
            <select aria-label="原型身份" :value="trial ? 'lsm_trial' : ws" @change="selectWorkspace">
              <option value="ydwm">味美</option>
              <option value="lsm">六膳门</option>
              <option value="lsm_trial">lsm_trial · 六膳门体验</option>
            </select>
          </label>
        </header>
        <main class="bi-content">
          <h1>{{ tool?.label || nav.entries.find(x => x.path === section)?.label }}</h1>

          <template v-if="section === overview.path">
            <section class="bi-section" aria-labelledby="bi-metrics">
              <h2 id="bi-metrics">综合指标</h2>
              <Finance v-if="ws === 'lsm'" compact @more="openFinance" />
              <p v-if="ws === 'lsm'" class="bi-note">无数据 · 黑湖本机快照未同步驾驶舱、分析概览和经营指标的独立指标来源。</p>
              <template v-else>
                <NativeSection v-for="item in nativeMetrics" :key="item.source" :source="item.source"
                  :label="item.label" :params="params" @metrics="dedupeMetrics(item.label, $event)" />
              </template>
            </section>
            <UCard id="warnings" class="bi-card">
              <template #header>
                <button class="bi-warning-toggle" :aria-expanded="warningOpen" aria-controls="bi-warnings-list" @click="warningOpen = !warningOpen">
                  <strong>预警汇总</strong><span>{{ warningOpen ? '收起' : '展开' }}</span>
                </button>
              </template>
              <p v-if="!warningOpen" class="bi-note">查看各模块的预警条数并跳转处理。</p>
              <ul v-show="warningOpen" id="bi-warnings-list">
                <li v-for="group in warningGroups" :key="group.id">
                  <a :href="href(group.path, group.tab)"><span>{{ group.label }}</span>
                    <span>{{ warningCount(group.id) === null ? '未取得条数' : warningCount(group.id) + ' 条' }} →</span></a>
                </li>
              </ul>
            </UCard>
            <div v-if="warningOpen && ws === 'ydwm'" class="bi-warning-probes" aria-hidden="true" inert>
              <NativeSection v-for="group in warningGroups" :key="group.id" :source="group.source"
                :label="group.label" :params="params" @warnings="nativeCounts[group.id] = $event" />
            </div>
            <section id="report" class="bi-section" aria-label="AI 经营报告">
              <Reports v-if="ws === 'ydwm' || S.source" :report-id="params.get('reportId') ?? undefined" :read-only="trial" />
              <p v-else-if="S.error" class="bi-note">无数据 · {{ S.error }}</p>
              <p v-else class="bi-note">正在读取 AI 经营报告来源…</p>
            </section>
          </template>

          <template v-else-if="section === production.path || section === business.path">
            <div role="tablist" :aria-label="section === production.path ? '生产与成本页签' : '经营分析页签'" class="bi-tabs" @keydown="moveTab">
              <template v-if="section === production.path">
                <div v-for="group in [{ label: '生产', items: nav.production }, { label: '成本', items: nav.cost }]"
                  :key="group.label" role="group" :aria-label="group.label" class="bi-tab-group">
                  <span class="bi-group-label">{{ group.label }}</span>
                  <button v-for="tab in group.items" :id="'bi-tab-' + tab.id" :key="tab.id" type="button" role="tab"
                    :aria-selected="activeTab.id === tab.id" :tabindex="activeTab.id === tab.id ? 0 : -1"
                    aria-controls="bi-tab-panel" @click="switchTab(tab.id)">{{ tab.label }}</button>
                </div>
              </template>
              <button v-else v-for="tab in nav.business" :id="'bi-tab-' + tab.id" :key="tab.id" type="button" role="tab"
                :aria-selected="activeTab.id === tab.id" :tabindex="activeTab.id === tab.id ? 0 : -1"
                aria-controls="bi-tab-panel" @click="switchTab(tab.id)">{{ tab.label }}</button>
            </div>
            <section id="bi-tab-panel" role="tabpanel" :aria-labelledby="'bi-tab-' + activeTab.id" class="bi-section" tabindex="0">
              <div v-if="activeWarnings?.length" class="bi-warning-block" aria-label="本页预警">
                <details><summary>本页预警 {{ activeWarnings.length }} 条</summary>
                  <ul><li v-for="item in activeWarnings" :key="item.id">{{ item.title }}</li></ul>
                </details>
              </div>
              <NativeSection v-if="ws === 'ydwm'" :key="nativeTab" :source="nativeTab" :label="activeTab.label" :params="params"
                @warnings="countKey && (nativeCounts[countKey] = $event)" />
              <Production v-else-if="activeTab.id === 'data-analysis' && rs('project').length && !params.get('section')" />
              <Quality v-else-if="activeTab.id === 'quality'" analysis-only />
              <Finance v-else-if="activeTab.id === 'finance'" />
              <NativeSection v-else-if="costFrame && params.get('section') !== 'yield-cost'"
                :key="costFrame" :source="costFrame" :label="activeTab.label" :params="params" frame />
              <p v-else-if="activeTab.id === 'data-analysis' && !usefulS" class="bi-note">正在读取生产来源…</p>
              <p v-else class="bi-note">无数据 · {{ lsmMissing[activeTab.id] || S.error || '本机原型未同步该分析视图的来源。' }}</p>
            </section>
          </template>

          <template v-else-if="section === inventory.path">
            <section id="inventory" class="bi-section"><h2>进销存总览</h2>
              <NativeSection v-if="ws === 'ydwm'" source="/analytics/supply-chain" label="进销存总览" :params="params" />
              <p v-else class="bi-note">无数据 · 黑湖来源未同步完整的进销存总览指标。</p>
            </section>
            <section id="material-price" class="bi-section"><h2>物料均价趋势</h2>
              <NativeSection v-if="ws === 'ydwm'" source="/warehouse/material-price-trend" label="物料均价趋势" :params="params" />
              <PriceTrend v-else page="pricetrend" />
            </section>
          </template>

          <section v-else-if="section === ask.path" class="bi-section">
            <NativeSection v-if="ws === 'ydwm'" :source="questionSource" label="数据问答" :params="params" />
            <template v-else>
              <p class="bi-note">本机六膳门问答使用黑湖工单快照。先选择要询问的工单。</p>
              <div v-if="scopeRows.length" class="bi-ask">
                <label>工单 <select v-model="subject" aria-label="工单"><option value="">请选择</option>
                  <option v-for="row in scopeRows" :key="rowId(row)" :value="rowId(row)">{{ row.projectCode }} · {{ row.productName }}</option>
                </select></label>
                <UButton :disabled="!subject" @click="activateSubject">问这张工单</UButton>
              </div>
              <p v-else-if="usefulS" class="bi-note">无数据 · {{ S.error || '快照未返回工单。' }}</p>
              <p v-else class="bi-note">正在读取工单…</p>
              <AiFloat v-if="S.current" :read-only="trial" />
            </template>
          </section>

          <section v-else-if="section === management.path" class="bi-section">
            <p v-if="tool && trial && !tool.trial" class="bi-note" role="status">当前体验身份无权访问此工具。</p>
            <NativeSection v-else-if="tool && !trial && params.get('view') === 'custom-reports' && tool.path === '/smart-bi/query-templates'"
              :source="'/unified/reports?ws=' + ws" label="自定义报表" :params="params" frame />
            <NativeSection v-else-if="tool && ws === 'ydwm'" :source="tool.path" :label="tool.label" :params="params" />
            <Reconcile v-else-if="tool?.path === '/external-software'" />
            <p v-else-if="tool" class="bi-note">无数据 · {{ toolMissing[tool.path] }}</p>
            <ul v-else class="bi-tool-list">
              <li v-for="item in tools" :key="item.path"><a :href="href(item.path)">{{ item.label }} →</a></li>
            </ul>
          </section>
        </main>
      </div>
    </div>
    <RecordDetail />
  </UApp>
</template>

<style scoped>
.bi-layout { min-height: 100vh; display: grid; grid-template-columns: 218px minmax(0, 1fr); }
.bi-sidebar { position: sticky; top: 0; align-self: start; display: flex; flex-direction: column; height: 100vh; border-right: 1px solid var(--cs-border); background: var(--cs-surface); overflow-y: auto; }
.bi-brand { height: 58px; padding: 16px 20px; font-size: var(--cs-type-title); font-weight: 650; border-bottom: 1px solid var(--cs-border); }
.bi-nav { display: grid; gap: 4px; padding: 16px 12px; }
.bi-group-label { color: var(--cs-muted); font-size: var(--cs-type-caption, .75rem); font-weight: 600; padding: 3px 9px; white-space: nowrap; }
.bi-menu-item, .bi-tool, .bi-workspace-link { display: block; padding: 8px 10px; color: inherit; border-radius: var(--cs-radius-sm); text-decoration: none; }
.bi-expand { display: flex; justify-content: space-between; align-items: center; width: 100%; text-align: left; }
.bi-nav ul { padding-left: 12px; margin: 0; }
.bi-menu-item:hover, .bi-tool:hover, .bi-workspace-link:hover { background: var(--cs-surface-subtle); }
.bi-menu-item[aria-current], .bi-tool[aria-current], .bi-current, .bi-tabs button[aria-selected=true] { background: var(--cs-primary-soft); color: var(--cs-primary); font-weight: 600; }
.bi-workspace-link { margin: auto 12px 12px; color: var(--cs-muted); }
.bi-top { display: flex; align-items: center; justify-content: space-between; gap: 12px; min-height: 58px; padding: 8px 24px; border-bottom: 1px solid var(--cs-border); background: var(--cs-surface); }
.bi-top label, .bi-ask label { display: flex; align-items: center; gap: 8px; }
.bi-content { display: grid; align-content: start; gap: 16px; max-width: 1550px; margin: auto; padding: 22px 24px 40px; }
.bi-section { display: grid; gap: 12px; padding: 16px; border: 1px solid var(--cs-border); border-radius: var(--cs-radius); background: var(--cs-surface); min-width: 0; }
.bi-section, .bi-card { scroll-margin-top: 16px; }
.bi-note { color: var(--cs-muted); }
.bi-tabs, .bi-tab-group, .bi-ask { display: flex; align-items: center; flex-wrap: wrap; gap: 5px; }
.bi-tabs { gap: 10px; border: 1px solid var(--cs-border); background: var(--cs-surface); padding: 8px; border-radius: var(--cs-radius); }
.bi-tabs button { padding: 7px 10px; border-radius: var(--cs-radius-sm); white-space: nowrap; }
.bi-tabs button:hover { color: var(--cs-primary); }
.bi-warning-toggle { display: flex; align-items: center; justify-content: space-between; width: 100%; text-align: left; }
.bi-warning-toggle span { color: var(--cs-primary); }
#bi-warnings-list a { display: flex; justify-content: space-between; padding: 6px 0; color: var(--cs-primary); }
.bi-warning-block { padding: 8px 12px; border-radius: var(--cs-radius-sm); background: var(--cs-warning-soft); }
.bi-warning-probes { position: fixed; left: -200vw; width: 1000px; height: 1px; overflow: hidden; pointer-events: none; }
.bi-warning-block li, .bi-tool-list li { padding: 4px 0; }
.bi-tool-list a { color: var(--cs-primary); }
.bi-ask { gap: 12px; }
@media (max-width: 720px) {
  .bi-layout { grid-template-columns: 1fr; }
  .bi-sidebar { position: static; height: auto; }
  .bi-nav { display: flex; flex-wrap: wrap; align-items: center; }
  .bi-expand { width: auto; gap: 8px; }
  .bi-top, .bi-content { padding-inline: 12px; }
}
</style>
