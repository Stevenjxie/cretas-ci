<script setup lang="ts">
import { CompatAlert, CompatButton, CompatCol, CompatDescriptions, CompatDescriptionsItem, CompatEmpty, CompatInput, CompatRadioButton, CompatRadioGroup, CompatResult, CompatRow, CompatSkeleton, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';

import ClayIllustration from '@/components/common/ClayIllustration.vue';
/**
 * 溯源查询 —— 一条批次从源头个体到出货的完整链路, 投屏讲「一条链路」时不用举手机。
 *
 * 信息架构照手机端 `screens/traceability/TraceabilityDetailScreen.tsx`, ⛔ 不多不少:
 *   溯源码卡 → 生产信息 → 「本批来自 N 头牛」横幅 → 来源链(按 depth 分组的时间线)
 *   → 加工环节 / 质检 / 出货 三张表(空数组不渲染, 页尾一行灰字合并说)
 * 来源链上挂了个体且后端给了个体主键的行可点 → 个体抽屉 (`IndividualDrawer.vue`)。
 *
 * 四态分开: 未查询 / 加载中 / 未找到批次 X / 出错(原话) / 有数据。
 * ⛔ 批次不存在**不**显示空表格装作没数据 —— 「没找到」和「找到了但是空的」是两件事。
 * ⛔ `traceCode` 为 null 说「未打印标签」, 不显示一个扫不回来的码, 也不拿批次号顶上。
 * ⛔ 「本批来自 N 头牛」的 N 由后端算 (lineage.sourceIndividualCount), 前端只显示。
 */
import { computed, onActivated, onBeforeUnmount, onDeactivated, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { Connection, Search } from '@element-plus/icons-vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import {
  findSalesOrdersForTrace,
  getBatchesForProductionPlans,
  exportEvidencePack,
  getEvidencePack,
  getFullTrace,
  getPlansBySalesOrder,
  getRecallImpact,
  getRecentTraceability,
  isTraceNotFound,
  type EvidenceMissingItem,
  type FullTraceResponse,
  type RecallImpact,
  type BoxTotals,
  type ProductionBatchTraceOption,
  type ProcessingStageInfo,
  type ProductionPlanTraceOption,
  type SalesOrderTraceOption,
  type TraceabilityListItem,
} from '@/api/traceability';
import { getSalesOrderDocumentTrace } from '@/api/documentTrace';
import { useT } from '@/i18n-pilot/useT';
import type { BusinessDocumentTrace, TraceDocument } from '@/types/businessDocumentTrace';
import { documentTraceTarget, traceDocumentLabel } from '@/utils/documentTraceNavigation';
import { displayProcessUnit } from '@/utils/processSheetUnits';
import { formatDateTime, formatLocalDateTimeMinute } from '@/utils/dateFormat';
import { bannerText, summarizeSourceIndividuals } from './lineageBanner';
import {
  depthLabel,
  emptySectionsLine,
  formatQueryTime,
  formatTimeRange,
  formatStageLossRate,
  isBlank,
  boxGapLines,
  qualityStatusCellText,
  qualityStatusLabel,
  qualityStatusTag,
  traceProductName,
  shipmentStatusLabel,
  shipmentStatusTag,
  type EmptySectionKey,
} from './traceDisplay';
import LineageNodeRow from './LineageNodeRow.vue';
import IndividualDrawer from './IndividualDrawer.vue';
import BatchDispositionEvidence from './BatchDispositionEvidence.vue';
import PotTracePanel from '@/components/pot/PotTracePanel.vue';
import TraceDagView from './TraceDagView.vue';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const canViewQuality = computed(() => permissionStore.canAccess('quality'));
const route = useRoute();
const router = useRouter();
const factoryId = computed(() => authStore.factoryId);

type Status = 'idle' | 'loading' | 'ready' | 'not-found' | 'error';

const batchInput = ref('');
const status = ref<Status>('idle');
/** 最近一次真正查过的批次号 —— 「未找到批次 X」里的 X 是它, 不是输入框里正在改的那个。 */
const queriedBatch = ref('');
const trace = ref<FullTraceResponse | null>(null);
const errorMessage = ref('');

type SourceMode = 'batch' | 'sales-order';
const sourceMode = ref<SourceMode>('batch');
const recentBatches = ref<TraceabilityListItem[]>([]);
const recentBatchesStatus = ref<'loading' | 'ready' | 'error'>('loading');
const recentBatchesError = ref('');
const salesOrderInput = ref('');
const salesOrders = ref<SalesOrderTraceOption[]>([]);
const salesPlans = ref<ProductionPlanTraceOption[]>([]);
const salesBatches = ref<ProductionBatchTraceOption[]>([]);
const selectedSalesOrder = ref<SalesOrderTraceOption | null>(null);
const selectedSalesPlan = ref<ProductionPlanTraceOption | null>(null);
const salesLookupStatus = ref<'idle' | 'loading' | 'ready' | 'error'>('idle');
const salesLookupError = ref('');
let salesLookupSequence = 0;
let recentLookupSequence = 0;
const salesDocumentTrace = ref<BusinessDocumentTrace | null>(null);

/** 追溯线「图 / 列表」切换, 默认图。 */
const viewMode = ref<'graph' | 'list'>('graph');

const drawerVisible = ref(false);
const drawerIndividualId = ref<string | null>(null);
let requestSequence = 0;
let pageIsActive = true;

function clearTrace() {
  ++requestSequence;
  status.value = 'idle';
  trace.value = null;
  errorMessage.value = '';
  queriedBatch.value = '';
  drawerVisible.value = false;
  drawerIndividualId.value = null;
}

watch(() => [factoryId.value, authStore.user?.id, route.query.batchNumber], () => {
  clearTrace();
  if (!pageIsActive || (route.name && route.name !== 'ProductionTraceability')) return;
  const q = route.query.batchNumber;
  batchInput.value = typeof q === 'string' ? q.trim() : '';
  if (batchInput.value) void runQuery(batchInput.value);
}, { immediate: true });

watch(() => [factoryId.value, authStore.user?.id] as const, async ([nextFactory, nextActor]) => {
  const request = ++recentLookupSequence;
  ++salesLookupSequence;
  salesOrders.value = [];
  salesPlans.value = [];
  salesBatches.value = [];
  salesDocumentTrace.value = null;
  salesDocumentTrace.value = null;
  selectedSalesOrder.value = null;
  selectedSalesPlan.value = null;
  salesLookupStatus.value = 'idle';
  salesLookupError.value = '';
  recentBatches.value = [];
  recentBatchesStatus.value = 'loading';
  recentBatchesError.value = '';
  if (!nextFactory) {
    recentBatchesStatus.value = 'ready';
    return;
  }
  const requestedFactory = nextFactory;
  const requestedActor = nextActor;
  try {
    const response = await getRecentTraceability(nextFactory, 1, 20);
    if (request !== recentLookupSequence || requestedFactory !== factoryId.value || requestedActor !== authStore.user?.id) return;
    if (!response.success || !response.data || !Array.isArray(response.data.content)) {
      throw new Error(response.message || t('traceability.traceability_index.text_61149d275144'));
    }
    recentBatches.value = response.data.content;
    recentBatchesStatus.value = 'ready';
  } catch (error) {
    if (request !== recentLookupSequence || requestedFactory !== factoryId.value || requestedActor !== authStore.user?.id) return;
    recentBatchesStatus.value = 'error';
    recentBatchesError.value = String((error as Error)?.message || t('traceability.traceability_index.text_26b94b4aa521'));
  }
}, { immediate: true });

// Daily workspace keeps tabs alive: read back new QC records on return.
onActivated(() => {
  pageIsActive = true;
  const batchNumber = route.query.batchNumber;
  if (typeof batchNumber === 'string' && batchNumber.trim() && status.value !== 'loading') {
    void runQuery(batchNumber.trim());
  }
});
onDeactivated(() => { pageIsActive = false; clearTrace(); });
onBeforeUnmount(() => { pageIsActive = false; clearTrace(); });

async function handleSearch() {
  const batchNumber = batchInput.value.trim();
  if (!batchNumber) return;
  selectedSalesOrder.value = null;
  selectedSalesPlan.value = null;
  // 地址栏同步, 让这一条链路可以被复制/收藏。replace 而不是 push: 连查三次不该留三条历史。
  if (route?.query?.batchNumber !== batchNumber) {
    await router.replace({ query: { ...route.query, batchNumber } });
    // The route watcher owns a changed deep link. Explicit refresh of the same batch still queries.
    if (queriedBatch.value === batchNumber && status.value !== 'idle') return;
  }
  await runQuery(batchNumber);
}

async function lookupSalesOrders() {
  const keyword = salesOrderInput.value.trim();
  if (!factoryId.value || !keyword) return;
  const request = ++salesLookupSequence;
  const requestedFactory = factoryId.value;
  const requestedActor = authStore.user?.id;
  salesLookupStatus.value = 'loading';
  salesLookupError.value = '';
  selectedSalesOrder.value = null;
  selectedSalesPlan.value = null;
  salesOrders.value = [];
  salesPlans.value = [];
  salesBatches.value = [];
  try {
    const orders = await findSalesOrdersForTrace(requestedFactory, keyword);
    if (request !== salesLookupSequence || requestedFactory !== factoryId.value || requestedActor !== authStore.user?.id) return;
    salesOrders.value = orders;
    salesLookupStatus.value = 'ready';
    if (salesOrders.value.length === 1) await selectSalesOrder(salesOrders.value[0]);
  } catch (error) {
    if (request !== salesLookupSequence || requestedFactory !== factoryId.value || requestedActor !== authStore.user?.id) return;
    salesLookupStatus.value = 'error';
    salesLookupError.value = String((error as Error)?.message || t('traceability.traceability_index.text_51cd38f56e94'));
  }
}

async function selectSalesOrder(order: SalesOrderTraceOption) {
  if (!factoryId.value) return;
  const request = ++salesLookupSequence;
  const requestedFactory = factoryId.value;
  const requestedActor = authStore.user?.id;
  selectedSalesOrder.value = order;
  selectedSalesPlan.value = null;
  salesPlans.value = [];
  salesBatches.value = [];
  salesLookupStatus.value = 'loading';
  salesLookupError.value = '';
  try {
    const plans = await getPlansBySalesOrder(requestedFactory, order.id);
    if (request !== salesLookupSequence || requestedFactory !== factoryId.value || requestedActor !== authStore.user?.id) return;
    const planIds = plans.map((plan) => String(plan.id));
    const [batches, documentTrace] = await Promise.all([
      getBatchesForProductionPlans(requestedFactory, planIds),
      getSalesOrderDocumentTrace(requestedFactory, order.id),
    ]);
    if (request !== salesLookupSequence || requestedFactory !== factoryId.value || requestedActor !== authStore.user?.id) return;
    salesPlans.value = plans;
    salesBatches.value = batches;
    if (!documentTrace.success || !documentTrace.data) throw new Error(documentTrace.message || t('traceability.traceability_index.text_83cb6d0e4a26'));
    salesDocumentTrace.value = documentTrace.data;
    salesLookupStatus.value = 'ready';
  } catch (error) {
    if (request !== salesLookupSequence || requestedFactory !== factoryId.value || requestedActor !== authStore.user?.id) return;
    salesLookupStatus.value = 'error';
    salesLookupError.value = String((error as Error)?.message || t('traceability.traceability_index.text_9a420c091688'));
  }
}

const salesUpstreamDocuments = computed<TraceDocument[]>(() =>
  (salesDocumentTrace.value?.documents ?? []).filter((document) =>
    document.documentType === 'PURCHASE_ORDER' || document.documentType === 'PURCHASE_RECEIPT',
  ),
);
function openTraceDocument(document: TraceDocument) {
  const target = documentTraceTarget(document);
  if (target) void router.push(target);
}

function selectSalesBatch(batch: ProductionBatchTraceOption, plan: ProductionPlanTraceOption) {
  selectedSalesPlan.value = plan;
  batchInput.value = batch.batchNumber;
  void runQuery(batch.batchNumber);
}

async function runQuery(batchNumber: string) {
  if (!factoryId.value) {
    status.value = 'error';
    errorMessage.value = t('traceability.traceability_index.text_0c2af89d10d3');
    return;
  }
  const request = ++requestSequence;
  const requestedFactory = factoryId.value;
  const requestedActor = authStore.user?.id;
  const isCurrent = () => pageIsActive && request === requestSequence
    && requestedFactory === factoryId.value && requestedActor === authStore.user?.id;
  status.value = 'loading';
  queriedBatch.value = batchNumber;
  trace.value = null;
  errorMessage.value = '';
  try {
    const res = await getFullTrace(requestedFactory, batchNumber);
    if (!isCurrent()) return;
    if (res.success && res.data) {
      if (res.data.production.factoryId !== requestedFactory) {
        status.value = 'error';
        errorMessage.value = t('traceability.traceability_index.text_13c1382ba1b8');
        return;
      }
      trace.value = res.data;
      status.value = 'ready';
    } else {
      // 拦截器对 success:false 一律 reject, 这个分支正常到不了; 到了就是拦截器变了。
      status.value = 'error';
      errorMessage.value = res.message || t('traceability.traceability_index.text_075de7fd8f56');
    }
  } catch (error) {
    if (!isCurrent()) return;
    if (isTraceNotFound(error)) {
      status.value = 'not-found';
    } else {
      status.value = 'error';
      errorMessage.value = String((error as Error)?.message || t('traceability.traceability_index.text_075de7fd8f56'));
    }
  }
}

// ── 验厂证据包导出（缺口 02）──────────────────────────────────────────────
const evidenceBusy = ref(false);
const evidenceNotice = ref<{ type: 'success' | 'error' | 'warning'; text: string } | null>(null);
const evidenceGaps = ref<EvidenceMissingItem[]>([]);
function saveBlob(blob: Blob, fileName: string) {
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = fileName;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  URL.revokeObjectURL(url);
}
async function downloadEvidencePack(batchNumber: string, withGaps: boolean) {
  const fid = factoryId.value;
  if (!fid) return;
  evidenceBusy.value = true;
  try {
    const blob = await exportEvidencePack(fid, batchNumber);
    saveBlob(blob, t('traceability.traceability_index.text_507c65bb1dc2', [batchNumber]));
    evidenceNotice.value = withGaps
      ? { type: 'warning', text: t('traceability.traceability_index.text_1da0cc5bdac7', [evidenceGaps.value.length]) }
      : { type: 'success', text: t('traceability.traceability_index.text_59eb76a422d6') };
  } catch (error) {
    evidenceNotice.value = { type: 'error', text: t('traceability.traceability_index.text_60d9040f7ac2', [String((error as Error)?.message || t('traceability.traceability_index.text_13a46616e16f'))]) };
  } finally {
    evidenceBusy.value = false;
  }
}
async function handleExportEvidencePack() {
  const fid = factoryId.value;
  const batchNumber = trace.value?.production.batchNumber;
  if (!fid || !batchNumber) return;
  evidenceBusy.value = true;
  evidenceNotice.value = null;
  evidenceGaps.value = [];
  try {
    const pack = await getEvidencePack(fid, batchNumber);
    if (pack.status === 'READY') {
      evidenceBusy.value = false;
      await downloadEvidencePack(pack.rootBatchNumber || batchNumber, false);
      return;
    }
    // GAPS 或未知状态：如实列出缺什么，不提示成功
    evidenceGaps.value = pack.missingEvidence;
    evidenceNotice.value = {
      type: 'warning',
      text: pack.status === 'GAPS'
        ? t('traceability.traceability_index.text_19d088b4d443', [pack.missingEvidence.length])
        : t('traceability.traceability_index.text_09873bda137f', [pack.status]),
    };
  } catch (error) {
    evidenceNotice.value = { type: 'error', text: t('traceability.traceability_index.text_8329cb5192f9', [String((error as Error)?.message || t('traceability.traceability_index.text_13a46616e16f'))]) };
  } finally {
    evidenceBusy.value = false;
  }
}

// ── 召回影响面箱数（缺口 01）──────────────────────────────────────────────
const recallImpact = ref<RecallImpact | null>(null);
const recallImpactError = ref('');
const recallImpactLoading = ref(false);
let impactSequence = 0;
async function loadRecallImpact() {
  const fid = factoryId.value;
  const batchId = trace.value?.production.batchId;
  recallImpact.value = null;
  recallImpactError.value = '';
  if (!fid || batchId == null) return;
  const seq = ++impactSequence;
  recallImpactLoading.value = true;
  try {
    const impact = await getRecallImpact(fid, 'PRODUCTION_BATCH', String(batchId));
    if (seq === impactSequence) recallImpact.value = impact;
  } catch (error) {
    if (seq === impactSequence) recallImpactError.value = String((error as Error)?.message || t('traceability.traceability_index.text_b51d3dc84bb3'));
  } finally {
    if (seq === impactSequence) recallImpactLoading.value = false;
  }
}
watch(() => trace.value?.production.batchNumber, () => { void loadRecallImpact(); });
const { t } = useT();
function boxText(totals?: BoxTotals | null, kind: 'stock' | 'shipped' = 'stock'): string {
  if (!totals) return t('traceability.traceability_index.text_d4b28e86b083');
  if (totals.complete && totals.totalBoxQuantity != null) return t('traceability.traceability_index.text_12bdd0683a10', [totals.totalBoxQuantity]);
  const known = totals.knownBoxSubtotal != null ? t('traceability.traceability_index.text_6a69f0ce8125', [totals.knownBoxSubtotal]) : '';
  // B8: 追溯范围里根本没有成品批次 / 发货单时, 缺的不是箱规 —— 如实说缺什么, 不让人去补箱规
  const codes = new Set((recallImpact.value?.boxExposure?.gaps ?? []).map((g) => g.code));
  if (codes.has('FINISHED_BATCH_SCOPE_EMPTY')) {
    return t('traceability.traceability_index.text_42e87ac1415f', [known]);
  }
  if (kind === 'shipped' && codes.has('SHIPMENT_SCOPE_EMPTY')) {
    return t('traceability.traceability_index.text_cb87c43a6614', [known]);
  }
  return t('common.recallBox.unknownSources', { count: totals.unknownSourceCount }) + known;
}
const boxGapMessages = computed(() => boxGapLines(recallImpact.value?.boxExposure?.gaps ?? []));

// ── 生产信息: 空值行不渲染 ──────────────────────────────────────────────────
const productionRows = computed(() => {
  const p = trace.value?.production;
  if (!p) return [];
  const rows: Array<{ label: string; value: string }> = [
    { label: t('traceability.index.label_cb5386f1a98a'), value: p.batchNumber },
    { label: t('traceability.index.label_4198a6b3c066'), value: traceProductName(p.productName) },
    { label: t('traceability.index.label_72639684fa53'), value: p.factoryName },
    { label: t('traceability.index.label_5f7ee6022bd9'), value: formatLocalDateTimeMinute(p.productionDate) },
    { label: t('traceability.index.label_a525346277ed'), value: p.supervisorName ?? '' },
    { label: t('traceability.index.label_e1506406a5bd'), value: p.equipmentName ?? '' },
    { label: t('traceability.index.label_a066e03cd3ac'), value: p.quantity != null ? `${p.quantity} ${p.unit || ''}`.trim() : '' },
    { label: t('traceability.index.label_8ef4733a9adc'), value: p.goodQuantity != null ? `${p.goodQuantity} ${p.unit || ''}`.trim() : '' },
    { label: t('traceability.index.label_6a04d0a94acc'), value: p.defectQuantity != null ? `${p.defectQuantity} ${p.unit || ''}`.trim() : '' },
  ];
  return rows.filter((r) => !isBlank(r.value));
});
const qualityLabel = computed(() => qualityStatusLabel(trace.value?.production.qualityStatus));

// ── 横幅 + 来源链 ───────────────────────────────────────────────────────────
const banner = computed(() => {
  const summary = summarizeSourceIndividuals(trace.value?.lineage);
  return summary.show ? bannerText(summary) : null;
});
/** 按 depth 从远到近排 —— 最远的来源排最上面, 读起来就是「从哪来 → 到这里」。 */
const lineageGroups = computed(() =>
  [...(trace.value?.lineage?.ancestors ?? [])].sort((a, b) => (b.depth ?? 0) - (a.depth ?? 0))
);
const ancestorCount = computed(() => lineageGroups.value.reduce((total, group) => total + group.nodes.length, 0));
const lineageUnavailable = computed(() => status.value === 'ready' && trace.value?.lineage == null);
/**
 * 多跳来源链已经包含一跳 (本批次的原料就是 depth=1 那一层), 有祖先时再列一遍「原材料」
 * 就是同一批牛出现两次。只有血缘没回填 / 引擎没拿到时才退回一跳列表。
 */
const showOneHopMaterials = computed(() => lineageGroups.value.length === 0);

// ── 三张表 + 页尾 ───────────────────────────────────────────────────────────
const processingStages = computed(() =>
  [...(trace.value?.processingStages ?? [])].sort((a, b) => (a.stageOrder ?? 0) - (b.stageOrder ?? 0))
);
const qualityInspections = computed(() => trace.value?.qualityInspections ?? []);
const shipments = computed(() => trace.value?.shipments ?? []);
const canOpenBatchEvidence = computed(() => trace.value?.production.factoryId === factoryId.value
  && Number.isSafeInteger(trace.value?.production.batchId) && Number(trace.value?.production.batchId) > 0);
function openBatchEvidence() {
  if (!canOpenBatchEvidence.value) return;
  void router.push({ path: `/production/batches/${trace.value!.production.batchId}` });
}
function openBatchQuality() {
  const p = trace.value?.production;
  if (p?.batchId == null) return;
  void router.push({ path: '/quality/inspections', query: { view: 'records', batchId: String(p.batchId), batchNumber: p.batchNumber } });
}
function openBatchRecall() {
  const p = trace.value?.production;
  if (p?.batchId == null) return;
  void router.push({ path: '/quality/recalls', query: { batchId: String(p.batchId) } });
}
const emptyLine = computed(() => {
  const empties: EmptySectionKey[] = [];
  if (processingStages.value.length === 0) empties.push('processingStages');
  if (qualityInspections.value.length === 0) empties.push('qualityInspections');
  if (shipments.value.length === 0) empties.push('shipments');
  return emptySectionsLine(empties);
});

/** 页尾「查询时间」。空串 = 后端没给 / 给的解析不了 —— 那一行整行不渲染, ⛔ 不显示 `-`。 */
const queryTimeText = computed(() => formatQueryTime(trace.value?.queryTime));

function percent(rate?: number | null): string {
  return rate == null ? '' : `${(rate * 100).toFixed(1)}%`;
}
function stageLoss(stage: ProcessingStageInfo) {
  const legacyUnit = stage.stageType === 'PROCESS_SHEET' ? '' : 'kg';
  const inUnit = stage.inputUnit || legacyUnit;
  const outUnit = stage.outputUnit || legacyUnit;
  return formatStageLossRate(stage.inputWeight, stage.outputWeight, inUnit === outUnit);
}
function processQuantities(stage: ProcessingStageInfo): string {
  if (stage.inputWeight == null || stage.outputWeight == null) return '';
  // Legacy stage weights were defined in kg; process-sheet quantities retain their native units.
  const legacyUnit = stage.stageType === 'PROCESS_SHEET' ? '' : 'kg';
  const inputUnit = stage.inputUnit || legacyUnit;
  const outputUnit = stage.outputUnit || legacyUnit;
  return `${stage.inputWeight} ${inputUnit ? displayProcessUnit(inputUnit) : t('traceability.traceability_index.text_39907d6930b3')} → ${stage.outputWeight} ${outputUnit ? displayProcessUnit(outputUnit) : t('traceability.traceability_index.text_39907d6930b3')}`;
}
function dateOnly(value?: string | null): string {
  return value ? value.split('T')[0] : '';
}

function openIndividual(id: string) {
  drawerIndividualId.value = id;
  drawerVisible.value = true;
}
</script>

<template>
  <div class="page-container trace-page">
    <div class="page-header">
      <div>
        <h2>{{ t('traceability.index.text_06e0c6eb48af') }}</h2>
        <p>{{ t('traceability.index.text_351716f4109f') }}</p>
      </div>
    </div>

    <UCard  class="content-card query-card">
      <div data-tour="trace.query" class="query-mode" role="tablist" :aria-label="t('traceability.index.aria_label_82dbde5b27d2')">
        <CompatButton :type="sourceMode === 'batch' ? 'primary' : 'default'" data-tour="trace.by-batch" data-testid="mode-batch" @click="sourceMode = 'batch'">
          {{ t('traceability.index.action_3acd971e9307') }}
        </CompatButton>
        <CompatButton :type="sourceMode === 'sales-order' ? 'primary' : 'default'" data-testid="mode-sales-order" @click="sourceMode = 'sales-order'">
          {{ t('traceability.index.action_f2be19803e72') }}
        </CompatButton>
      </div>
      <form v-if="sourceMode === 'batch'" class="query-bar" @submit.prevent="handleSearch">
        <CompatInput
          v-model="batchInput"
          data-tour="trace.input"
          data-tour-control="input"
          data-tour-action="type"
          :prefix-icon="Search"
          clearable
          :placeholder="t('traceability.index.placeholder_b47327edad8f')"
          data-testid="batch-input"
          @keyup.enter="handleSearch"
        />
        <UButton
          color="primary"
          type="submit"
          data-tour="trace.search"
          data-tour-action="click"
          @click.prevent="handleSearch"
          :loading="status === 'loading'"
          :disabled="!batchInput.trim()"
          data-testid="search-button"
        >
          {{ t('traceability.index.action_bcd6771e08ec') }}
        </UButton>
      </form>
      <div v-if="sourceMode === 'sales-order'" class="sales-order-trace" data-testid="sales-order-trace">
        <form class="query-bar" @submit.prevent="lookupSalesOrders">
          <UInput v-model="salesOrderInput" :placeholder="t('traceability.index.placeholder_eb9aa9ac7147')" data-testid="sales-order-input" />
          <UButton color="primary" type="submit" :loading="salesLookupStatus === 'loading'" :disabled="!salesOrderInput.trim()" data-testid="sales-order-search">
            {{ t('traceability.index.action_c4719a723cfd') }}
          </UButton>
        </form>
        <CompatAlert v-if="salesLookupStatus === 'error'" type="error" :title="salesLookupError" :closable="false" data-testid="sales-order-error" />
        <CompatEmpty v-else-if="salesLookupStatus === 'ready' && salesOrders.length === 0" :description="t('traceability.index.description_c5b0b0c66b88')" :image-size="60" data-testid="sales-order-empty" />
        <div v-else-if="salesOrders.length > 1" class="sales-order-options" data-testid="sales-order-options">
          <UButton v-for="order in salesOrders" :key="order.id" variant="link" color="primary" @click="selectSalesOrder(order)">
            {{ order.orderNumber }}
          </UButton>
        </div>
        <CompatAlert v-if="selectedSalesOrder && salesLookupStatus === 'ready'" type="info" :closable="false" data-testid="sales-order-anchor">
          {{ t('traceability.index.text_1fa1f762cd49') }} <strong>{{ selectedSalesOrder.orderNumber }}</strong> {{ t('traceability.index.text_2875bfaad818') }}
        </CompatAlert>
        <div v-if="selectedSalesOrder && salesLookupStatus === 'ready'" class="sales-source-documents" data-testid="sales-source-documents">
          <span class="sales-plan-title">{{ t('traceability.index.text_ac37ca8c7e88') }}</span>
          <template v-if="salesUpstreamDocuments.length > 0">
            <UButton
              v-for="document in salesUpstreamDocuments"
              :key="`${document.documentType}-${document.documentId}`"
              variant="link"
              color="primary"
              data-testid="sales-source-document"
              @click="openTraceDocument(document)"
            >
              {{ traceDocumentLabel(document.documentType) }} {{ document.documentNumber || document.documentId }}
            </UButton>
          </template>
          <span v-else data-testid="sales-source-documents-empty">{{ t('traceability.index.text_f5bc71d33004') }}</span>
        </div>
        <CompatEmpty v-if="selectedSalesOrder && salesLookupStatus === 'ready' && salesBatches.length === 0" :description="t('traceability.index.description_17a99e5d3a29')" :image-size="60" data-testid="sales-batch-empty" />
        <div v-for="plan in salesPlans" :key="plan.id" class="sales-plan-group">
          <div class="sales-plan-title">{{ t('traceability.index.text_d8393f4287a5') }} {{ plan.planNumber || plan.id }}</div>
          <UButton
            v-for="batch in salesBatches.filter(item => item.productionPlanId === plan.id)"
            :key="batch.id"
            variant="link"
            color="primary"
            data-testid="sales-batch-option"
            @click="selectSalesBatch(batch, plan)"
          >
            {{ t('traceability.index.action_620226469b1a') }} {{ batch.batchNumber }}
          </UButton>
        </div>
      </div>
    </UCard>

    <UCard v-if="sourceMode === 'batch'"  class="content-card recent-batches" data-tour="trace.recent" :data-tour-data="recentBatchesStatus === 'loading' ? 'loading' : recentBatches.length ? 'ready' : 'empty'" data-testid="recent-batches">
      <div class="card-title">{{ t('traceability.index.text_477f75f714f4') }}</div>
      <CompatSkeleton v-if="recentBatchesStatus === 'loading'" :rows="2" animated data-testid="recent-batches-loading" />
      <CompatAlert v-else-if="recentBatchesStatus === 'error'" type="error" :title="recentBatchesError" :closable="false" data-testid="recent-batches-error" />
      <CompatEmpty v-else-if="recentBatches.length === 0" :description="t('traceability.index.description_eac2635b9c56')" :image-size="60" data-testid="recent-batches-empty" />
      <CompatTable v-else :data="recentBatches" size="small" data-testid="recent-batches-table">
        <CompatTableColumn prop="batchNumber" :label="t('traceability.index.label_cb5386f1a98a')" min-width="170">
          <template #default="{ row }"><span data-tour="trace.batch-number">{{ row.batchNumber }}</span></template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('traceability.index.label_aea82737cc01')" min-width="140">
          <template #default="{ row }">{{ traceProductName(row.productName) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('traceability.index.label_5f7ee6022bd9')" min-width="130">
          <template #default="{ row }">{{ formatLocalDateTimeMinute(row.productionDate) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('traceability.index.label_55847d2e5bed')" min-width="100">
          <template #default="{ row }"><span data-testid="recent-batch-quality">{{ qualityStatusCellText(row.qualityStatus) }}</span></template>
        </CompatTableColumn>
        <CompatTableColumn prop="completedQuantity" :label="t('traceability.index.label_5e29d121dda0')" min-width="90" />
        <CompatTableColumn :label="t('traceability.index.label_ed31fbb483ee')" width="90">
          <template #default="{ row }">
            <UButton variant="link" color="primary" data-testid="recent-batch-query" @click="selectedSalesOrder = null; selectedSalesPlan = null; batchInput = row.batchNumber; void runQuery(row.batchNumber)">{{ t('traceability.index.action_bcd6771e08ec') }}</UButton>
          </template>
        </CompatTableColumn>
      </CompatTable>
    </UCard>

    <!-- 未查询 -->
    <CompatEmpty
      v-if="status === 'idle'"
      :description="t('traceability.index.description_b7f2d4c8980f')"
      :image-size="80"
      data-testid="trace-idle"
    />

    <!-- 加载中 -->
    <UCard v-else-if="status === 'loading'"  class="content-card" data-testid="trace-loading">
      <CompatSkeleton :rows="6" animated />
    </UCard>

    <!-- 未找到: ⛔ 不显示空表格装作没数据 -->
    <CompatResult
      v-else-if="status === 'not-found'"
      icon="warning"
      :title="t('traceability.traceability_index.text_af82422cdd30', [queriedBatch])"
      :sub-title="t('traceability.index.sub_title_c416567c1d8c')"
      data-testid="trace-not-found"
    />

    <!-- 出错: 原话显示 -->
    <CompatAlert
      v-else-if="status === 'error'"
      type="error"
      :title="t('traceability.traceability_index.text_c5ca73297bb9', [errorMessage])"
      :closable="false"
      show-icon
      data-testid="trace-error"
    />

    <!-- 有数据 -->
    <template v-else-if="status === 'ready' && trace">
      <CompatAlert v-if="selectedSalesOrder" type="info" :closable="false" class="trace-anchor" data-testid="trace-sales-anchor">
        <div data-testid="trace-document-anchors">
          {{ t('traceability.index.text_1fa1f762cd49') }} {{ selectedSalesOrder.orderNumber }}<span v-if="selectedSalesPlan"> {{ t('traceability.index.text_f1e018eb31e1') }} {{ selectedSalesPlan.planNumber || selectedSalesPlan.id }}</span>
          <span v-if="trace.shipments.length > 0"> {{ t('traceability.index.text_ee4d22aaf1e4') }}{{ trace.shipments.map(shipment => shipment.shipmentNumber).join('、') }}</span>
          <span v-else> {{ t('traceability.index.text_f18b88af8bc0') }}</span>
        </div>
      </CompatAlert>
      <CompatRow :gutter="16" class="trace-row">
        <!-- 溯源码卡 -->
        <CompatCol :xs="24" :md="8">
          <UCard  class="content-card trace-code-card" data-testid="trace-code-card">
            <div class="trace-code-card__label">{{ t('traceability.index.text_20176b24824e') }}</div>
            <div v-if="trace.traceCode" class="trace-code-card__code" data-testid="trace-code">
              {{ trace.traceCode }}
            </div>
            <div v-else class="trace-code-card__missing" data-testid="trace-code-missing">{{ t('traceability.index.text_87c4347e48b4') }}</div>
            <div class="trace-code-card__batch" data-testid="trace-code-batch">
              {{ t('traceability.index.text_cb5386f1a98a') }} <span class="mono">{{ trace.production.batchNumber }}</span>
            </div>
          </UCard>
        </CompatCol>

        <!-- 生产信息 -->
        <CompatCol :xs="24" :md="16">
          <UCard  class="content-card" data-testid="production-card">
            <template #header>
              <span class="card-title">{{ t('traceability.index.text_2d8aa52af832') }}</span>
              <UButton v-if="canOpenBatchEvidence" variant="link" color="primary" data-testid="batch-evidence-link" @click="openBatchEvidence">{{ t('traceability.index.action_354140be8c06') }}</UButton>
            </template>
            <CompatDescriptions :column="2" size="default">
              <CompatDescriptionsItem v-for="row in productionRows" :key="row.label" :label="row.label">
                <span :class="{ mono: row.label === t('traceability.traceability_index.text_cb5386f1a98a') }">{{ row.value }}</span>
              </CompatDescriptionsItem>
              <CompatDescriptionsItem v-if="qualityLabel" :label="t('traceability.index.label_a19057a3d4b3')">
                <CompatTag :type="qualityStatusTag(trace.production.qualityStatus)" size="small" data-testid="quality-status">
                  {{ qualityLabel }}
                </CompatTag>
              </CompatDescriptionsItem>
            </CompatDescriptions>
          </UCard>
        </CompatCol>
      </CompatRow>

      <!-- 「本批来自 N 头牛」横幅 —— 前面一个图标让投屏时一眼抓到, 文案本身不变 -->
      <div v-if="banner" class="source-banner" data-testid="source-individual-banner">
        <span class="source-banner__icon" data-testid="source-individual-banner-icon"><Connection /></span>
        <span>{{ banner }}</span>
      </div>

      <!-- 追溯线: 图 / 列表 切换, 默认图 -->
      <UCard  class="content-card" data-testid="trace-view-card">
        <template #header>
          <span class="card-title">{{ t('traceability.index.text_1b9605793aea') }}</span>
          <CompatRadioGroup v-model="viewMode" size="small" class="card-title__trailing" data-testid="trace-view-toggle">
            <CompatRadioButton value="graph" data-testid="trace-view-graph">{{ t('traceability.index.text_8013578e5e87') }}</CompatRadioButton>
            <CompatRadioButton value="list" data-testid="trace-view-list">{{ t('traceability.index.text_aedd6814ff8c') }}</CompatRadioButton>
          </CompatRadioGroup>
        </template>
        <TraceDagView
          v-if="viewMode === 'graph'"
          :trace="trace"
          @open-individual="openIndividual"
          @open-evidence="openBatchEvidence"
          @open-quality="openBatchQuality"
          @open-batch="(b: string) => router.push({ path: '/production/traceability', query: { batchNumber: b } })"
        />
        <p v-else class="muted">{{ t('traceability.index.text_8b2b9ff8bef0') }}</p>
      </UCard>

      <!-- 来源链 -->
      <UCard v-if="viewMode === 'list'"  class="content-card" data-testid="lineage-card">
        <template #header>
          <ClayIllustration v-if="trace.materials.length" name="trace-material" :width="26" :height="26" class="align-middle mr-2" />
          <span class="card-title">{{ t('traceability.index.text_f75c9ebac2dd') }}</span>
          <span v-if="ancestorCount > 0" class="card-title__trailing">
            {{ ancestorCount }} {{ t('traceability.index.text_a8ca2a7e4484') }}
          </span>
        </template>

        <CompatAlert v-if="trace.sharedInputSourceBatchNumber" type="info" :closable="false" show-icon
          :title="t('traceability.index.title_dcc953f75c75')" data-testid="shared-input-notice">
          <p>{{ t('traceability.index.text_aabb44751c1d') }}</p>
          <UButton variant="link" color="primary" data-testid="shared-input-source-link"
            @click="router.push({ path: '/production/traceability', query: { batchNumber: trace.sharedInputSourceBatchNumber } })">
            {{ t('traceability.index.action_c289536eb27f') }} {{ trace.sharedInputSourceBatchNumber }} {{ t('traceability.index.action_c12743eeea3f') }}
          </UButton>
        </CompatAlert>

        <!-- ① 本次没拿到 —— 与「没有上游」是两句话 -->
        <p v-if="lineageUnavailable" class="muted" data-testid="lineage-unavailable">
          {{ t('traceability.index.text_6d78c371f331') }}
        </p>
        <!-- ② 确实没有上游 -->
        <p v-else-if="lineageGroups.length === 0 && trace.sharedInputSourceBatchNumber" class="muted" data-testid="lineage-shared">
          {{ t('traceability.index.text_921f20673b27') }}
        </p>
        <p v-else-if="lineageGroups.length === 0" class="muted" data-testid="lineage-empty">
          {{ t('traceability.index.text_fe8f47ee16d6') }}
        </p>
        <!-- ③ 有链 -->
        <el-timeline v-else class="lineage-timeline" data-testid="lineage-timeline">
          <el-timeline-item
            v-for="group in lineageGroups"
            :key="group.depth"
            type="primary"
            :hollow="group.depth !== 1"
            placement="top"
            :timestamp="depthLabel(group.depth)"
            :data-depth="group.depth"
          >
            <div class="lineage-group">
              <LineageNodeRow
                v-for="node in group.nodes"
                :key="`${node.nodeType}#${node.nodeId || node.batchNumber || 'unnamed'}`"
                :node="node"
                show-supplier
                @open-individual="openIndividual"
              />
            </div>
          </el-timeline-item>
        </el-timeline>

        <!-- 一跳原料: 只在没有多跳祖先时退回显示 (有祖先时来源链已经画过 depth=1 那层) -->
        <CompatTable
          v-if="showOneHopMaterials && trace.materials.length > 0"
          :data="trace.materials"
          size="small"
          class="one-hop-table"
          data-testid="materials-table"
        >
          <CompatTableColumn prop="batchNumber" :label="t('traceability.index.label_89c47ef5e018')" width="180" />
          <CompatTableColumn prop="materialName" :label="t('traceability.index.label_e63280c7ebcc')" min-width="140" />
          <CompatTableColumn :label="trace.sharedInputSourceBatchNumber ? t('traceability.index.label_fbc77b9e0675') : t('traceability.index.label_07aa510e346c')" width="120">
            <template #default="{ row }">{{ row.quantity != null ? `${row.quantity} ${row.unit || ''}` : '' }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="receiptDate" :label="t('traceability.index.label_12adbd42e7c9')" width="120" />
        </CompatTable>
      </UCard>

      <!-- S3-16 按锅追溯 -->
      <PotTracePanel
        v-if="factoryId && trace.production.factoryId === factoryId"
        :factory-id="factoryId"
        :root-production-batch-id="trace.production.batchId ?? null"
        :nodes="lineageGroups.flatMap(g => g.nodes)"
      />

      <!-- 加工环节 -->
      <UCard v-if="viewMode === 'list' && processingStages.length > 0"  class="content-card" data-testid="processing-card">
        <template #header>
          <span class="card-title">{{ t('traceability.index.text_d24da4abd393') }}</span>
          <span class="card-title__trailing">{{ processingStages.length }} {{ t('traceability.index.text_46b393e3d684') }}</span>
        </template>
        <CompatTable :data="processingStages" size="default" data-testid="processing-table">
          <CompatTableColumn :label="t('traceability.index.label_648cd106a0b7')" min-width="160">
            <template #default="{ row }">{{ t('traceability.index.text_af50a0fe2a50') }}{{ row.stageOrder }}{{ t('traceability.index.text_d59ee5172bcd') }} {{ row.stageName || row.stageType }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="operatorName" :label="t('traceability.index.label_454ed9f387d4')" width="120" />
          <CompatTableColumn prop="equipmentName" :label="t('traceability.index.label_e1506406a5bd')" width="140" />
          <CompatTableColumn :label="t('traceability.index.label_e77e3d58b0dc')" width="100">
            <template #default="{ row }">{{ row.durationMinutes != null ? t('traceability.traceability_index.text_c65627ead130', [row.durationMinutes]) : '' }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('traceability.index.label_282d8f66c77e')" width="160">
            <template #default="{ row }">
              <ClayIllustration v-if="row.inputWeight != null && row.outputWeight != null" name="trace-feed" :width="24" :height="24" class="align-middle mr-1" />
              {{ processQuantities(row) }}
            </template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('traceability.index.label_95c52b9d8ede')" width="100">
            <template #default="{ row }">
              <span :title="stageLoss(row).reason" data-testid="stage-loss-rate">{{ stageLoss(row).text }}</span>
            </template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('traceability.index.label_fbffda229a2e')" width="100">
            <template #default="{ row }">{{ percent(row.passRate) }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('traceability.index.label_8b6ff498515b')" min-width="200">
            <template #default="{ row }">{{ formatTimeRange(row.startTime, row.endTime) }}</template>
          </CompatTableColumn>
        </CompatTable>
      </UCard>

      <!-- 质检 -->
      <UCard v-if="trace.production.batchId != null"  class="content-card" data-testid="quality-entry">
        <div class="card-title">{{ t('traceability.index.text_21c011242433') }}</div>
        <p v-if="qualityInspections.length === 0">{{ t('traceability.index.text_fe38ec354b0b') }}</p>
        <p v-else>{{ t('traceability.index.text_5103be5e5d5b') }}</p>
        <UButton color="neutral" variant="outline" v-if="canViewQuality" @click="openBatchQuality">{{ t('traceability.index.action_4c4505785752') }}</UButton>
        <UButton color="neutral" variant="outline" v-if="canViewQuality" @click="openBatchRecall">{{ t('traceability.index.action_63a67a876622') }}</UButton>
        <UButton color="neutral" variant="outline" :loading="evidenceBusy" data-testid="export-evidence-pack"
          @click="handleExportEvidencePack">{{ t('traceability.index.action_4a6f0a0b410f') }}</UButton>
        <div v-if="evidenceNotice" class="evidence-notice" data-testid="evidence-notice">
          <CompatAlert :type="evidenceNotice.type" :closable="false" show-icon :title="evidenceNotice.text" />
          <ul v-if="evidenceGaps.length > 0" data-testid="evidence-gaps">
            <li v-for="(g, i) in evidenceGaps" :key="i">
              {{ g.kind }}{{ g.batchNumber ? `（${g.batchNumber}）` : '' }}：{{ g.detail }}
            </li>
          </ul>
          <UButton color="neutral" variant="outline" v-if="evidenceGaps.length > 0" size="sm" :loading="evidenceBusy" data-testid="export-evidence-pack-anyway"
            @click="downloadEvidencePack(trace.production.batchNumber, true)">{{ t('traceability.index.action_2bacd0ea4087') }}</UButton>
        </div>
        <BatchDispositionEvidence v-if="canViewQuality && qualityInspections.length > 0"
          :factory-id="trace.production.factoryId" :batch-id="trace.production.batchId" />
      </UCard>
      <!-- 召回影响面：在库 / 已发箱数 -->
      <UCard v-if="trace.production.batchId != null"  class="content-card" data-testid="recall-box-card">
        <div class="card-title">{{ t('traceability.index.text_7f93a69a139d') }}</div>
        <p v-if="recallImpactLoading">{{ t('traceability.index.text_033377d7e7b1') }}</p>
        <p v-else-if="recallImpactError" data-testid="recall-box-error">{{ t('traceability.index.text_c8b3efbedac1') }}{{ recallImpactError }}</p>
        <template v-else-if="recallImpact">
          <p data-testid="recall-box-stock"><ClayIllustration name="trace-pack" :width="24" :height="24" class="align-middle mr-1" />{{ t('traceability.index.text_f40cea1b896c') }}{{ boxText(recallImpact.boxExposure?.stock) }}</p>
          <p data-testid="recall-box-shipped">{{ t('traceability.index.text_3f7d544f37bd') }}{{ boxText(recallImpact.boxExposure?.shipped, 'shipped') }}</p>
          <ul v-if="boxGapMessages.length > 0" data-testid="recall-box-gaps">
            <li v-for="(m, i) in boxGapMessages" :key="i">{{ m }}</li>
          </ul>
          <p class="recall-box-hint">{{ t('traceability.index.text_daf890732225') }}</p>
        </template>
      </UCard>
      <UCard v-if="viewMode === 'list' && qualityInspections.length > 0"  class="content-card" data-testid="quality-card">
        <template #header>
          <span class="card-title">{{ t('traceability.index.text_9201783cb6bb') }}</span>
          <span class="card-title__trailing">{{ qualityInspections.length }} {{ t('traceability.index.text_172fb7e67b9b') }}</span>
        </template>
        <CompatTable :data="qualityInspections" size="default" data-testid="quality-table">
          <CompatTableColumn :label="t('traceability.index.label_c88eebcb32d0')" width="140">
            <template #default="{ $index }">{{ t('traceability.index.text_62d5fdc41b11') }}{{ $index + 1 }}{{ t('traceability.index.text_172fb7e67b9b') }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('traceability.index.label_6512eaafcc4d')" width="120">
            <template #default="{ row }">{{ dateOnly(row.inspectionDate) }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('traceability.index.label_d264b078ab42')" width="120">
            <template #default="{ row }">{{ row.inspectorName || (row.inspectorId != null ? t('traceability.traceability_index.text_a23222f6b986', [row.inspectorId]) : '') }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('traceability.index.label_bb7ef73495dd')" width="120">
            <template #default="{ row }">
              <CompatTag :type="qualityStatusTag(row.result)" size="small">{{ qualityStatusLabel(row.result) || t('traceability.index.text_63ec276c6386') }}</CompatTag>
            </template>
          </CompatTableColumn>
          <CompatTableColumn prop="sampleSize" :label="t('traceability.index.label_c4eda86e5406')" width="90" />
          <CompatTableColumn prop="passCount" :label="t('traceability.index.label_59775c86cc07')" width="110" />
          <CompatTableColumn prop="failCount" :label="t('traceability.index.label_005631823943')" width="120" />
          <CompatTableColumn :label="t('traceability.index.label_0e152f6ab5d4')" width="110">
            <template #default="{ row }">{{ row.passRate != null ? `${row.passRate}%` : '' }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="remarks" :label="t('traceability.index.label_daede9881787')" min-width="160" show-overflow-tooltip />
        </CompatTable>
      </UCard>

      <!-- 出货 -->
      <UCard v-if="viewMode === 'list' && shipments.length > 0"  class="content-card" data-testid="shipment-card">
        <template #header>
          <span class="card-title">{{ t('traceability.index.text_adada1b9e718') }}</span>
          <span class="card-title__trailing">{{ shipments.length }} {{ t('traceability.index.text_26092b300f84') }}</span>
        </template>
        <CompatTable :data="shipments" size="default" data-testid="shipment-table">
          <CompatTableColumn prop="shipmentNumber" :label="t('traceability.index.label_7c9e03f7f57f')" width="180" />
          <CompatTableColumn :label="t('traceability.index.label_221bacff6f10')" width="200">
            <template #default="{ row }">
              <span v-if="row.shipmentTimeSource === 'LINEAGE_EVENT' && row.shippedAt" data-testid="actual-shipment-time">{{ formatDateTime(row.shippedAt) }}</span>
              <span v-else-if="row.shipmentTimeSource === 'LEGACY_DATE_ONLY' && row.shipmentDate">{{ dateOnly(row.shipmentDate) }}{{ t('traceability.index.text_f8c1491b53d8') }}</span>
              <span v-else>{{ t('traceability.index.text_b0e74b099c81') }}</span>
            </template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('traceability.index.label_e495a5504d18')" width="140">
            <template #default="{ row }">{{ dateOnly(row.plannedDeliveryDate) || t('traceability.index.text_7450cc5b16e2') }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="customerName" :label="t('traceability.index.label_ad4af312dbc2')" min-width="160" />
          <CompatTableColumn :label="t('traceability.index.label_5e29d121dda0')" width="120">
            <template #default="{ row }">{{ row.quantity != null ? `${row.quantity} ${row.unit || ''}` : '' }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="logisticsCompany" :label="t('traceability.index.label_0173a4bad64a')" width="140" />
          <CompatTableColumn prop="trackingNumber" :label="t('traceability.index.label_a01f8e0ecaf7')" width="160" />
          <CompatTableColumn :label="t('traceability.index.label_6320b4a8722a')" width="100">
            <template #default="{ row }">
              <CompatTag :type="shipmentStatusTag(row.status)" size="small">{{ shipmentStatusLabel(row.status) }}</CompatTag>
            </template>
          </CompatTableColumn>
        </CompatTable>
      </UCard>

      <!-- 三段里真正为空的那些, 合成一行灰字; 一段都不空时这一行不出现。 -->
      <p v-if="emptyLine" class="muted footer-line" data-testid="empty-sections-line">{{ emptyLine }}</p>
      <p v-if="queryTimeText" class="muted footer-line" data-testid="query-time">{{ t('traceability.index.text_082e7c97deb5') }} {{ queryTimeText }}</p>
    </template>

    <IndividualDrawer
      v-model="drawerVisible"
      :individual-id="drawerIndividualId"
      :factory-id="factoryId"
    />
  </div>
</template>

<style scoped lang="scss">
.page-container {
  padding: 20px;
}

// 右下角客服浮球 (AppLayout 的 InlineCustomerService: 48px, 距底 24px) 是 fixed 定位,
// 滚到底时会盖住来源链最后一行的 chevron。底部多留 48+24+24, 让最后一行永远在它上面。
.trace-page {
  padding-bottom: 96px;
}

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 16px;

  h2 {
    margin: 0;
    font-size: var(--font-size-lg);
    color: var(--el-text-color-primary);
  }

  p {
    margin: 4px 0 0;
    color: var(--el-text-color-secondary);
    font-size: 13px;
  }
}

.content-card {
  border-radius: 10px;
  margin-bottom: 16px;
}

.query-mode {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
}

.sales-order-trace {
  display: grid;
  gap: 12px;
  margin-top: 12px;
}

.sales-order-options,
.sales-plan-group {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.sales-plan-title {
  color: var(--el-text-color-secondary);
  font-size: var(--font-size-sm);
}

.recent-batches {
  margin-bottom: 16px;
}

.trace-anchor {
  margin-bottom: 16px;
}

// 按钮轨道定宽: grid 的 `auto` 轨道会被拉伸吃掉整行剩余宽度, 实测「查询」按钮被拉到 ~600px。
.query-bar {
  display: grid;
  grid-template-columns: minmax(260px, 480px) 120px;
  gap: 12px;
  align-items: center;
}

.card-title {
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.card-title__trailing {
  margin-left: 12px;
  font-size: var(--font-size-sm);
  color: var(--el-text-color-secondary);
}

.mono {
  font-family: var(--font-family-mono);
}

.muted {
  margin: 0;
  color: var(--el-text-color-secondary);
}

.footer-line {
  text-align: center;
  font-size: var(--font-size-sm);
  margin-bottom: 8px;
}

// ⛔ 不把溯源码卡拉到与右侧生产信息卡等高 —— 它只有三行, 强制等高就是下半张空白。

.trace-code-card {
  &__label {
    font-size: var(--font-size-sm);
    color: var(--el-text-color-secondary);
  }

  &__code {
    margin-top: 4px;
    font-family: var(--font-family-mono);
    font-size: var(--font-size-lg);
    font-weight: 600;
    color: var(--el-text-color-primary);
    word-break: break-all;
  }

  &__missing {
    margin-top: 4px;
    font-size: var(--font-size-md);
    color: var(--el-text-color-secondary);
  }

  &__batch {
    margin-top: 12px;
    color: var(--el-text-color-regular);
  }
}

// 与首页「现场作业」瓷砖同一族: 一条「这批货从活体来」的信息横幅, 不是警告, ⛔ 不用棕黄。
.source-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 16px;
  padding: 12px 16px;
  border-radius: 10px;
  background-color: var(--el-color-primary-light-9);
  color: var(--el-color-primary-dark-2);
  font-size: var(--font-size-md);
  font-weight: 600;

  &__icon {
    flex: none;
    font-size: 20px;
  }
}

.lineage-timeline {
  padding-left: 4px;
}

.lineage-group {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.one-hop-table {
  margin-top: 8px;
}
</style>
