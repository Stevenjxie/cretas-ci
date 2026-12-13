<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import ClayIllustration from '@/components/common/ClayIllustration.vue';
/**
 * 溯源 DAG 追溯线 —— 原料批次 → 工序 → 本批次 → 质检 / 下游批次 / 出货 → 客户, 正查反查一张图。
 * 点节点 = 看详情 + 高亮它的整条上下游链路, 其余变淡。边的组装规则与缺口见 `traceGraph.ts`。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { VueFlow, Handle, MarkerType, Position, useVueFlow, type Dimensions, type Edge, type Node, type NodeChange } from '@vue-flow/core';
import { Background } from '@vue-flow/background';
import { Controls, ControlButton } from '@vue-flow/controls';
import type { FullTraceResponse } from '@/api/traceability';
import { APP_SCROLL_SELECTOR } from '@/utils/returnNavigation';
import { layoutTraceDag } from './traceDagLayout';
import {
  buildTraceGraph,
  chainOf,
  dagFitZoom,
  DAG_FIT_PADDING as FIT_PADDING,
  DAG_MIN_ZOOM,
  DAG_FONT,
  DAG_NODE_H,
  DAG_NODE_W,
  type TraceNodeKind,
} from './traceGraph';
import '@vue-flow/core/dist/style.css';
import '@vue-flow/core/dist/theme-default.css';
import '@vue-flow/controls/dist/style.css';

const props = defineProps<{ trace: FullTraceResponse }>();
const emit = defineEmits<{
  (e: 'open-individual', id: string): void;
  (e: 'open-evidence'): void;
  (e: 'open-quality'): void;
  (e: 'open-batch', batchNumber: string): void;
}>();

const NODE_W = DAG_NODE_W;
const NODE_H = DAG_NODE_H;
const FLOW_ID = 'trace-dag-flow';
const ROOT_ID = 'root';
const MAX_CANVAS_HEIGHT = 880;

const KIND_LABEL: Record<TraceNodeKind, string> = {
  get upstream() { return t('traceability.traceability_tracedagview.text_a9ab292ea9fe'); },
  get stage() { return t('traceability.traceability_tracedagview.text_648cd106a0b7'); },
  get root() { return t('traceability.traceability_tracedagview.text_0b44f5887dc3'); },
  get quality() { return t('traceability.traceability_tracedagview.text_8a4bd8a4a5a9'); },
  get downstream() { return t('traceability.traceability_tracedagview.text_a8a9d6f9a545'); },
  get shipment() { return t('traceability.traceability_tracedagview.text_23068a5d80ce'); },
  get customer() { return t('traceability.traceability_tracedagview.text_ad4af312dbc2'); },
};
const nodeIllustrations: Partial<Record<TraceNodeKind, string>> = {
  stage: 'trace-process',
  shipment: 'trace-ship',
  customer: 'trace-customer',
};

const graph = computed(() => buildTraceGraph(props.trace));
const selectedId = ref<string | null>(null);
const initialFocus = ref(true);
let autoScrollToRoot = true;
watch(() => props.trace, () => {
  selectedId.value = null;
  initialFocus.value = true;
  autoScrollToRoot = true;
});

const chain = computed(() => (selectedId.value ? chainOf(graph.value, selectedId.value) : null));

const nodeSizes = ref(new Map<string, Dimensions>());
function updateNodeSizes(changes: NodeChange[]) {
  for (const change of changes) {
    if (change.type === 'remove') nodeSizes.value.delete(change.id);
    if (change.type !== 'dimensions') continue;
    const previous = nodeSizes.value.get(change.id);
    if (previous?.width !== change.dimensions.width || previous.height !== change.dimensions.height) {
      nodeSizes.value.set(change.id, change.dimensions);
    }
  }
}

// 画布视窗留在固定栏下方。图在可读下限仍放不下时，保留完整的可滚动区域。
const canvasEl = ref<HTMLElement | null>(null);
const controlsEl = ref<HTMLElement | null>(null);
const legendEl = ref<HTMLElement | null>(null);
const containerW = ref(0);
const topInset = ref(0);
const legendHeight = ref(0);
const horizontalScrollbar = ref(0);
const availableHeight = ref(MAX_CANVAS_HEIGHT);
const { setViewport } = useVueFlow(FLOW_ID);
const layout = computed(() => layoutTraceDag(graph.value.nodes, nodeSizes.value, containerW.value));
const zoom = computed(() => Math.min(
  dagFitZoom(containerW.value, layout.value.width),
  dagFitZoom(Math.max(1, availableHeight.value - horizontalScrollbar.value - 2), layout.value.height),
));
const graphWidth = computed(() => Math.ceil(layout.value.width * zoom.value) + 2 * FIT_PADDING);
const graphHeight = computed(() => Math.ceil(layout.value.height * zoom.value) + 2 * FIT_PADDING);
const canvasHeight = computed(() => Math.min(
  availableHeight.value,
  Math.max(360, graphHeight.value + horizontalScrollbar.value + 2),
));

function fixedBars(): Iterable<HTMLElement> {
  return canvasEl.value?.closest('.app-main')?.querySelectorAll<HTMLElement>(
    ':scope > .app-header, :scope > .workspace-tabs',
  ) ?? [];
}

function measureCanvas() {
  const el = canvasEl.value;
  if (!el?.clientWidth) return;
  containerW.value = el.clientWidth;
  horizontalScrollbar.value = Math.max(0, el.offsetHeight - el.clientHeight - 2 * el.clientTop);
  let bottom = 0;
  for (const bar of fixedBars()) {
    const { position, top } = getComputedStyle(bar);
    if (position === 'sticky' || position === 'fixed') {
      bottom = Math.max(bottom, (parseFloat(top) || 0) + bar.getBoundingClientRect().height);
    }
  }
  const legend = legendEl.value;
  legendHeight.value = legend ? legend.offsetHeight + (parseFloat(getComputedStyle(legend).marginBottom) || 0) : 0;
  topInset.value = bottom;
  const toolbarHeight = controlsEl.value?.offsetHeight ?? 0;
  availableHeight.value = Math.max(1, Math.min(
    MAX_CANVAS_HEIGHT,
    window.innerHeight - topInset.value - legendHeight.value - toolbarHeight - 2 * FIT_PADDING,
  ));
}

function applyViewport() {
  const el = canvasEl.value;
  if (!el) return;
  el.scrollLeft = 0;
  el.scrollTop = 0;
  const y = Math.max(FIT_PADDING, (el.clientHeight - layout.value.height * zoom.value) / 2);
  void setViewport({ x: FIT_PADDING, y, zoom: zoom.value });
}

function alignGraph(onlyIfRootHidden = false) {
  const legend = legendEl.value;
  const toolbar = controlsEl.value;
  const el = canvasEl.value;
  if (!legend || !toolbar || !el?.clientWidth) return;
  const content = legend.closest<HTMLElement>(APP_SCROLL_SELECTOR);
  const scrollPane = content && content.scrollHeight > content.clientHeight ? content : null;
  const paneBounds = scrollPane?.getBoundingClientRect();
  const safeTop = Math.max(topInset.value, paneBounds?.top ?? 0) + FIT_PADDING;
  const safeBottom = Math.min(window.innerHeight, paneBounds?.bottom ?? window.innerHeight) - FIT_PADDING;
  if (onlyIfRootHidden) {
    const root = el.querySelector<HTMLElement>('[data-kind="root"]');
    if (!root) return;
    const canvas = el.getBoundingClientRect();
    const bounds = root.getBoundingClientRect();
    if (bounds.left < canvas.left || bounds.right > canvas.left + el.clientWidth) {
      el.scrollLeft += bounds.left - canvas.left - FIT_PADDING;
    }
    if (bounds.top < canvas.top || bounds.bottom > canvas.top + el.clientHeight) {
      el.scrollTop += bounds.top - canvas.top - FIT_PADDING;
    }
    const { top, bottom } = root.getBoundingClientRect();
    const delta = top < safeTop ? top - safeTop : Math.max(0, bottom - safeBottom);
    if (delta) (scrollPane ?? window).scrollBy({ top: delta, behavior: 'instant' });
    return;
  }

  const top = legend.getBoundingClientRect().top;
  if (top < safeTop || toolbar.getBoundingClientRect().bottom > safeBottom) {
    (scrollPane ?? window).scrollBy({ top: top - safeTop, behavior: 'instant' });
  }
}

async function showInitialRoot() {
  applyViewport();
  await nextTick();
  if (initialFocus.value && autoScrollToRoot) alignGraph(true);
}

async function fitTrace() {
  autoScrollToRoot = false;
  measureCanvas();
  await nextTick();
  applyViewport();
  alignGraph();
}

let observer: ResizeObserver | null = null;
onMounted(() => {
  const el = canvasEl.value;
  if (!el) return;
  measureCanvas();
  window.addEventListener('resize', measureCanvas);
  if (typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(measureCanvas);
    observer.observe(el);
    if (controlsEl.value) observer.observe(controlsEl.value);
    if (legendEl.value) observer.observe(legendEl.value);
    for (const bar of fixedBars()) observer.observe(bar);
  }
});
onBeforeUnmount(() => {
  window.removeEventListener('resize', measureCanvas);
  observer?.disconnect();
});
watch([layout, zoom, canvasHeight], showInitialRoot, { flush: 'post' });

type NodeState = 'selected' | 'chain' | 'dim' | 'normal';
function stateOf(id: string): NodeState {
  if (!chain.value) return id === ROOT_ID && initialFocus.value ? 'selected' : 'normal';
  if (id === selectedId.value) return 'selected';
  return chain.value.nodes.has(id) ? 'chain' : 'dim';
}

const flowNodes = computed<Node[]>(() =>
  graph.value.nodes.map((n) => {
    const { x, y } = layout.value.positions.get(n.id)!;
    return {
      id: n.id,
      type: 'trace',
      position: { x, y },
      data: { node: n, state: stateOf(n.id) },
      draggable: false,
      selectable: false,
    };
  }),
);
const flowEdges = computed<Edge[]>(() =>
  graph.value.edges.map((e) => {
    const inChain = chain.value?.edges.has(e.id) ?? false;
    const dim = !!chain.value && !inChain;
    const source = layout.value.positions.get(e.source)!;
    const target = layout.value.positions.get(e.target)!;
    const crossesRow = source.row !== target.row;
    const color = inChain ? '#2563eb' : '#64748b';
    return {
      id: e.id,
      source: e.source,
      target: e.target,
      sourceHandle: crossesRow ? 'turn-out' : source.reversed ? 'out-left' : 'out-right',
      targetHandle: crossesRow ? 'turn-in' : target.reversed ? 'in-right' : 'in-left',
      markerEnd: { type: MarkerType.ArrowClosed, color },
      animated: inChain,
      class: inChain ? 'trace-edge is-chain' : dim ? 'trace-edge is-dim' : 'trace-edge',
      style: { stroke: color, strokeWidth: inChain ? 3 : 1.5, opacity: dim ? 0.2 : 1 },
    };
  }),
);

const selectedNode = computed(() => graph.value.nodes.find((n) => n.id === selectedId.value) ?? null);
const chainSummary = computed(() => {
  if (!selectedNode.value || !chain.value) return '';
  const upstream = new Set<string>();
  const downstream = new Set<string>();
  const sel = selectedNode.value.id;
  // 区分上下游: 沿边方向各走一遍
  const walk = (dir: 'up' | 'down', into: Set<string>) => {
    const queue = [sel];
    const seen = new Set(queue);
    while (queue.length) {
      const cur = queue.shift()!;
      for (const e of graph.value.edges) {
        const from = dir === 'down' ? e.source : e.target;
        const to = dir === 'down' ? e.target : e.source;
        if (from === cur && !seen.has(to)) { seen.add(to); into.add(to); queue.push(to); }
      }
    }
  };
  walk('up', upstream);
  walk('down', downstream);
  return t('traceability.traceability_tracedagview.text_e1538268941d', [upstream.size, downstream.size]);
});

function onNodeClick(id: string) {
  initialFocus.value = false;
  selectedId.value = selectedId.value === id ? null : id;
}

function clearSelection() {
  initialFocus.value = false;
  selectedId.value = null;
}

const actionLabel = computed(() => {
  const target = selectedNode.value?.target;
  if (!target) return '';
  switch (target.type) {
    case 'individual': return t('traceability.traceability_tracedagview.text_3c31e6d849ce');
    case 'batch-evidence': return t('traceability.traceability_tracedagview.text_354140be8c06');
    case 'quality': return t('traceability.traceability_tracedagview.text_2f624affae13');
    case 'trace-batch': return t('traceability.traceability_tracedagview.text_462516f9683d', [target.batchNumber]);
  }
  return '';
});
function runAction() {
  const target = selectedNode.value?.target;
  if (!target) return;
  if (target.type === 'individual') emit('open-individual', target.id);
  else if (target.type === 'batch-evidence') emit('open-evidence');
  else if (target.type === 'quality') emit('open-quality');
  else emit('open-batch', target.batchNumber);
}

const TONE_CLASS: Record<string, string> = {
  success: 'bg-green-100 text-green-700',
  warning: 'bg-amber-100 text-amber-700',
  danger: 'bg-red-100 text-red-700',
  neutral: 'bg-slate-100 text-slate-600',
};
const STATE_CLASS: Record<NodeState, string> = {
  selected: 'border-blue-600 ring-2 ring-blue-300 shadow-md',
  chain: 'border-blue-400 shadow',
  dim: 'border-slate-200 opacity-30',
  normal: 'border-slate-300',
};
</script>

<template>
  <div data-testid="trace-dag">
    <div ref="legendEl" class="mb-2 flex flex-wrap gap-x-4 gap-y-1 text-xs text-slate-500" data-testid="trace-dag-columns">
      <span v-for="(c, i) in graph.columns.filter(Boolean)" :key="i">{{ c }}</span>
      <span class="ml-auto">{{ t('production.trace_dag.guide') }}</span>
    </div>
    <div
      ref="canvasEl"
      class="trace-dag-canvas w-full overflow-auto rounded-lg border border-slate-200 bg-slate-50"
      :style="{ height: `${canvasHeight}px` }"
      data-testid="trace-dag-canvas"
      role="region"
      :aria-label="t('traceability.traceability_tracedagview.text_be3a7964b50a')"
      tabindex="0"
    >
      <VueFlow
        :id="FLOW_ID"
        :nodes="flowNodes"
        :edges="flowEdges"
        :default-viewport="{ x: FIT_PADDING, y: FIT_PADDING, zoom }"
        :min-zoom="DAG_MIN_ZOOM"
        :max-zoom="1.5"
        :style="{ minWidth: `${graphWidth}px`, minHeight: `${graphHeight}px` }"
        :zoom-on-scroll="false"
        :prevent-scrolling="false"
        :nodes-draggable="false"
        :nodes-connectable="false"
        :elements-selectable="false"
        @init="showInitialRoot"
        @nodes-change="updateNodeSizes"
        @pane-click="clearSelection"
      >
        <template #node-trace="{ id, data }">
          <div
            class="w-max cursor-pointer whitespace-nowrap rounded-lg border bg-white p-2 text-left"
            :style="{ minWidth: `${NODE_W}px`, minHeight: `${NODE_H}px` }"
            :class="STATE_CLASS[data.state as NodeState]"
            :data-testid="`dag-node-${id}`"
            data-tour="trace.node"
            data-tour-action="click"
            :data-node-id="id"
            :data-kind="data.node.kind"
            :data-state="data.state"
            :data-linked="data.node.linked ? 'true' : 'false'"
            role="button"
            tabindex="0"
            @click.stop="onNodeClick(id)"
            @keydown.enter.prevent="onNodeClick(id)"
          >
            <Handle id="in-left" type="target" :position="Position.Left" class="trace-dag-handle" />
            <Handle id="in-right" type="target" :position="Position.Right" class="trace-dag-handle" />
            <Handle id="turn-in" type="target" :position="Position.Top" class="trace-dag-handle" />
            <div class="mb-1 flex items-center justify-between gap-1">
              <span class="flex items-center gap-1 font-semibold text-slate-500" :style="{ fontSize: `${DAG_FONT.label}px` }" data-testid="dag-node-kind">
                <ClayIllustration v-if="nodeIllustrations[data.node.kind as TraceNodeKind]"
                  :name="nodeIllustrations[data.node.kind as TraceNodeKind]!" :width="20" :height="20" />
                {{ KIND_LABEL[data.node.kind as TraceNodeKind] }}
              </span>
              <span class="rounded px-1.5 py-0.5" :class="TONE_CLASS[data.node.tone]" :style="{ fontSize: `${DAG_FONT.label}px` }" data-testid="dag-node-status">{{ data.node.statusText }}</span>
            </div>
            <div class="font-semibold text-slate-900" :style="{ fontSize: `${DAG_FONT.title}px`, lineHeight: 1.4 }" :title="data.node.title" data-testid="dag-node-title">{{ data.node.title }}</div>
            <div v-for="l in data.node.lines" :key="l.label" class="flex justify-between gap-2 text-slate-600" :style="{ fontSize: `${DAG_FONT.line}px`, lineHeight: 1.45 }" data-testid="dag-node-line">
              <span class="shrink-0">{{ l.label }}</span>
              <span :class="{ 'text-slate-400': l.value === t('traceability.traceability_tracedagview.text_7450cc5b16e2') }">{{ l.value }}</span>
            </div>
            <Handle id="out-right" type="source" :position="Position.Right" class="trace-dag-handle" />
            <Handle id="out-left" type="source" :position="Position.Left" class="trace-dag-handle" />
            <Handle id="turn-out" type="source" :position="Position.Bottom" class="trace-dag-handle" />
          </div>
        </template>
        <Background pattern-color="#e2e8f0" :gap="20" />
      </VueFlow>
    </div>
    <div ref="controlsEl" class="pt-2">
      <Controls class="trace-dag-controls">
        <template #control-fit-view>
          <ControlButton :title="t('production.trace_dag.fit')" data-testid="trace-dag-fit" @click="fitTrace">
            <svg viewBox="0 0 32 30" width="14" height="14" aria-hidden="true">
              <path fill="currentColor" d="M3 4h9v3H6v6H3zM29 4h-9v3h6v6h3zM3 26h9v-3H6v-6H3zM29 26h-9v-3h6v-6h3z" />
            </svg>
          </ControlButton>
        </template>
      </Controls>
    </div>

    <div
      v-if="selectedNode"
      class="mt-3 rounded-lg border border-blue-200 bg-blue-50 p-3 text-sm"
      data-testid="trace-dag-detail"
      data-tour="trace.node-detail"
    >
      <div class="flex flex-wrap items-center gap-2">
        <strong class="text-slate-900">{{ selectedNode.title }}</strong>
        <span class="rounded px-1.5 py-0.5 text-xs" :class="TONE_CLASS[selectedNode.tone]">{{ selectedNode.statusText }}</span>
        <span class="text-xs text-slate-500" data-testid="trace-dag-chain-summary">{{ chainSummary }}</span>
        <button
          v-if="actionLabel"
          type="button"
          class="ml-auto rounded bg-blue-600 px-3 py-1 text-xs text-white hover:bg-blue-700"
          data-testid="trace-dag-action"
          @click="runAction"
        >{{ actionLabel }}</button>
      </div>
      <div class="mt-2 grid grid-cols-1 gap-x-6 gap-y-1 sm:grid-cols-2">
        <div v-for="l in selectedNode.lines" :key="l.label" class="flex gap-2">
          <span class="text-slate-500">{{ l.label }}</span>
          <span :class="{ 'text-slate-400': l.value === t('traceability.traceability_tracedagview.text_7450cc5b16e2') }">{{ l.value }}</span>
        </div>
      </div>
      <p v-if="!selectedNode.linked" class="mt-2 text-xs text-amber-700" data-testid="trace-dag-unlinked">
        {{ t('production.trace_dag.unlinked') }}
      </p>
    </div>
  </div>
</template>

<style scoped>
.trace-dag-canvas {
  scrollbar-gutter: stable;
}

.trace-dag-handle {
  opacity: 0;
}

.trace-dag-controls {
  position: static;
  display: flex;
  width: fit-content;
  margin: 0;
}
</style>
