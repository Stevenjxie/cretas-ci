<script setup lang="ts">
import { CompatAlert, CompatDialog, CompatForm, CompatFormItem, CompatInput, CompatInputNumber, CompatOption, CompatSelect, CompatTag } from '@/components/compat';
import { ElMessage } from 'element-plus';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { ref, computed, watch, unref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get, post } from '@/api/request';
import type { CsTableColumn as TableColumn } from '@/types/csTable';
import { badgeColor } from '@/utils/csBadge';
import iconVision from '@/assets/quality/icon-vision.webp';
import imgVision from '@/assets/quality/ai-visual-inspection.webp';
import CanvasDynamicFields from '@/components/canvas/CanvasDynamicFields.vue';
import CanvasAwareWrapper from '@/components/canvas/CanvasAwareWrapper.vue';
import type { TableRow } from '@/types/api';
import { TableFooter } from '@/components/list';
import CsBatchNoSearch from '@/components/cs/CsBatchNoSearch.vue';
import CsRelativeDate from '@/components/cs/CsRelativeDate.vue';
import type { RelativeDateKey, RelativeRange } from '@/utils/listFilters';
import { useListSummary } from '@/composables/useListSummary';
import { formatSummaryForAI } from '@/utils/aiSummaryContext';
import type { ListSummaryRequest } from '@/types/listSummary';
import ProductionBatchPicker from '../ProductionBatchPicker.vue';
import UpstreamMissingHint from '@/components/common/UpstreamMissingHint.vue';
import { useCreateAndReturn } from '@/composables/useCreateAndReturn';
import DynamicQualityInspectionForm from './DynamicQualityInspectionForm.vue';
import { canReviewPassingReinspection } from '../reinspectionRelease';
import { inspectionNumberLabel, hasInspectionNumber } from '../inspectionNumber';
import { hasDynamicItems, type DynamicQualityForm, type DynamicQualitySubmitResponse } from './dynamicQualityInspection';
import {
  inspectionStages, objectsByStage, readStandardVersions,
  type InspectionObject, type InspectionObjectType, type InspectionStage,
  type InspectionStageFilter, type InspectionStandardOption,
} from './inspectionStage';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const props = defineProps<{ analysisOnly?: boolean }>();
const canWrite = computed(() => !props.analysisOnly && permissionStore.canWrite('quality'));
const { goCreate } = useCreateAndReturn();
const route = useRoute();
const router = useRouter();
const scopedBatchId = ref('');
const scopedBatch = ref<TableRow | null>(null);
const contextError = ref('');
const contextLoading = ref(false);
const hasBatchContext = computed(() => route.query.batchId != null);

function returnToTrace() {
  const batchNumber = scopedBatch.value?.batchNumber;
  if (typeof batchNumber === 'string') {
    void router.push({ path: '/production/traceability', query: { batchNumber } });
  }
}

const RESULT_ITEMS = [
  { label: t('quality.inspections_list.label_c84ad61b176d'), value: 'PASS' },
  { label: t('quality.inspections_list.label_08f69e042710'), value: 'FAIL' },
  { label: t('quality.inspections_list.label_aca30fe44524'), value: 'CONDITIONAL' },
];
const PAGE_SIZE_ITEMS = [10, 20, 50, 100].map((n) => ({ label: `${n} 条/页`, value: n }));
const C = { class: { th: 'text-center', td: 'text-center' } };
const columns = computed<TableColumn<TableRow>[]>(() => [
  { id: 'id', header: '质检编号' },
  { id: 'stage', header: t('quality.inspectionStage.stage') },
  { accessorKey: 'batchNumber', header: t('quality.inspectionStage.object'), meta: { class: { td: 'min-w-56 whitespace-nowrap' } } },
  { id: 'standardVersion', header: t('quality.inspectionStage.version'), meta: { class: { td: 'max-w-44 truncate' } } },
  { accessorKey: 'productName', header: '品名', meta: { class: { td: 'max-w-32 truncate' } } },
  { accessorKey: 'notes', header: '备注', meta: { class: { td: 'max-w-36 truncate' } } },
  { id: 'sampleSize', header: '抽样量', meta: C },
  { id: 'inspector', header: '质检员', meta: C },
  { id: 'result', header: '检测结果', meta: C },
  { accessorKey: 'qualityGrade', header: '等级', meta: C },
  { id: 'passRate', header: '抽检合格率', meta: C },
  { accessorKey: 'inspectionDate', header: '检测日期' },
  { id: 'actions', header: '操作', meta: { class: { td: 'whitespace-nowrap' } } },
]);

const loading = ref(false);
const submitting = ref(false);
const tableData = ref<TableRow[]>([]);
const pagination = ref({ page: 1, size: 10, total: 0 });
const stageFilter = ref<InspectionStageFilter>('ALL');
const stagesWithCounts = [...inspectionStages, 'UNASSIGNED'] as const;
const stageCounts = ref<Partial<Record<Exclude<InspectionStageFilter, 'ALL'>, number>>>({});
const stageTabs = computed(() => {
  const counts = stageCounts.value;
  const all = stagesWithCounts.every(stage => counts[stage] != null)
    ? stagesWithCounts.reduce((sum, stage) => sum + (counts[stage] ?? 0), 0) : undefined;
  return (['ALL', ...stagesWithCounts] as const).map(value => ({
    value,
    label: t('quality.inspectionStage.tab', {
      stage: t(`quality.inspectionStage.${value}`),
      count: (value === 'ALL' ? all : counts[value]) ?? '—',
    }),
  }));
});

function changeStage(value: InspectionStageFilter) {
  stageFilter.value = value;
  handleSearch();
}

const searchKeyword = ref('');
const filterResult = ref('');
// 批量批次号 (BL21) / 相对日期 (BL23): 匹配与过滤都在后端, 前端只传条件
const batchNos = ref<string[]>([]);
const dateKey = ref<RelativeDateKey | ''>('');
const dateRange = ref<{ from: string; to: string } | null>(null);
const batchNoSearchRef = ref<InstanceType<typeof CsBatchNoSearch> | null>(null);

async function searchBatchNos(nos: string[]) {
  if (!factoryId.value) throw new Error('未选择工厂');
  const res = await get<{ found: string[]; missing: string[] }>(
    `/${factoryId.value}/processing/quality/inspections/batch-no-check`,
    { params: { batchNos: nos.join(',') } },
  );
  if (!res.success || !res.data) throw new Error(res.message || '批量查询失败');
  batchNos.value = nos;
  pagination.value.page = 1;
  await loadData();
  return { found: pagination.value.total, missing: res.data.missing };
}

function clearBatchNos() {
  batchNos.value = [];
  pagination.value.page = 1;
  void loadData();
}

function onDateChange(range: RelativeRange | null) {
  dateRange.value = range ? { from: range.from, to: range.to } : null;
  pagination.value.page = 1;
  void loadData();
}

// U-FOOTER-1
const summaryRequest = ref<ListSummaryRequest>({ filterConditions: {} });
const { summary: footerSummary, loading: footerLoading } = useListSummary('qualityInspection', summaryRequest);
const FOOTER_LABELS: Record<string, string> = { '共': '全部记录' };
const footerStats = computed(() => (unref(footerSummary)?.stats ?? []).map((st) => ({
  ...st,
  label: FOOTER_LABELS[st.label] ?? st.label,
  unit: st.unit === '项' ? '条' : st.unit,
})));

// 新建对话框
const dialogVisible = ref(false);
const dynamicForm = ref<DynamicQualityForm | null>(null);
const dynamicFormLoading = ref(false);
const dynamicFormError = ref('');
let dynamicRequest = 0;
const dynamicDialogMode = computed(() => dynamicFormLoading.value || !!dynamicFormError.value || hasDynamicItems(dynamicForm.value));
const dialogForm = ref({
  batchId: '',
  sampleSize: null as number | null,
  sampleUnit: '个',
  passCount: null as number | null,
  failCount: null as number | null,
  result: '' as string,
  notes: '',
  customFields: {} as TableRow,
});
const entryStage = ref<InspectionStage>('IN_PROCESS');
const objectTypes = computed(() => objectsByStage[entryStage.value]);
const objectType = ref<InspectionObjectType>('PRODUCTION_BATCH');
const countSampleUnit = computed(() => ['个', '件'].includes(dialogForm.value.sampleUnit));

// Normalize derived values before they reach the inputs, balance check or request.
function sampleAmount(value: number) {
  return Number(value.toFixed(countSampleUnit.value ? 0 : 2));
}
const objectNumber = ref('');
const selectedObject = ref<InspectionObject | null>(null);
const materialMatches = ref<InspectionObject[]>([]);
const objectCandidates = ref<InspectionObject[]>([]);
const candidateKeyword = ref('');
const visibleCandidates = computed(() => {
  const selected = selectedObject.value;
  const candidates = objectCandidates.value;
  // Clearing a remote search reloads only the first page. Keep the chosen label available.
  return selected && !candidateKeyword.value && !candidates.some(item => item.id === selected.id)
    ? [selected, ...candidates] : candidates;
});
const selectedCandidateId = computed({
  get: () => selectedObject.value?.id ?? '',
  set: (id: string) => {
    objectRequest++;
    lookingUpObject.value = false;
    selectedObject.value = visibleCandidates.value.find(candidate => candidate.id === id) ?? null;
    objectNumber.value = selectedObject.value?.number ?? '';
    materialMatches.value = [];
  },
});
const objectCandidatesLoading = ref(false);
const objectCandidatesError = ref('');
let objectCandidatesRequest = 0;
let objectCandidatesTimer: ReturnType<typeof setTimeout> | undefined;
const lookingUpObject = ref(false);
const selectedStandardId = ref('');
const standardOptions = ref<InspectionStandardOption[]>([]);
const standardLoading = ref(false);
const standardError = ref('');
const selectedStandard = computed(() => standardOptions.value.find(item => item.id === selectedStandardId.value));
const entryIsProduction = computed(() => entryStage.value === 'IN_PROCESS');
const productionSelection = computed(() => ({
  inspectionStage: 'IN_PROCESS' as const,
  inspectionObjectType: 'PRODUCTION_BATCH' as const,
  inspectionObjectId: dialogForm.value.batchId,
}));
let objectRequest = 0;
let standardRequest = 0;

function clearSelection() {
  objectRequest++;
  selectedObject.value = null;
  materialMatches.value = [];
  lookingUpObject.value = false;
}

function invalidateObject() {
  clearSelection();
  clearTimeout(objectCandidatesTimer);
  objectCandidatesRequest++;
  objectCandidatesLoading.value = false;
  candidateKeyword.value = '';
  objectCandidates.value = [];
  objectNumber.value = '';
}

async function loadObjectCandidates(keyword = '') {
  if (entryIsProduction.value || !factoryId.value) return;
  const request = ++objectCandidatesRequest;
  candidateKeyword.value = keyword.trim();
  objectCandidatesLoading.value = true;
  objectCandidatesError.value = '';
  try {
    const result = await get<InspectionObject[]>(`/${factoryId.value}/processing/quality/inspection-objects`, {
      params: { stage: entryStage.value, type: objectType.value, ...(keyword.trim() ? { keyword: keyword.trim() } : {}) },
    });
    if (request !== objectCandidatesRequest) return;
    if (result.success && Array.isArray(result.data)) objectCandidates.value = result.data;
    else objectCandidatesError.value = result.message || t('quality.inspectionStage.objectCandidatesLoadError');
  } catch (error) {
    if (request === objectCandidatesRequest) objectCandidatesError.value = error instanceof Error ? error.message : t('quality.inspectionStage.objectCandidatesLoadError');
  } finally {
    if (request === objectCandidatesRequest) objectCandidatesLoading.value = false;
  }
}

function searchObjectCandidates(keyword: string) {
  clearTimeout(objectCandidatesTimer);
  objectCandidatesTimer = setTimeout(() => { void loadObjectCandidates(keyword); }, 250);
}

function selectMaterialBatch(id: string) {
  selectedObject.value = materialMatches.value.find(batch => batch.id === id) ?? null;
}

async function lookUpObject() {
  const number = objectNumber.value.trim();
  if (!number || !factoryId.value) return;
  const request = ++objectRequest;
  const type = objectType.value;
  lookingUpObject.value = true;
  selectedObject.value = null;
  materialMatches.value = [];
  try {
    if (type === 'MATERIAL_BATCH') {
      const result = await get<InspectionObject[]>(`/${factoryId.value}/processing/quality/inspection-material-batches`, {
        params: { number },
      });
      if (request !== objectRequest) return;
      if (!result.success || !result.data?.length) {
        throw new Error(result.message || t('quality.inspectionStage.objectRequired'));
      }
      materialMatches.value = result.data;
      if (result.data.length === 1) selectMaterialBatch(result.data[0].id);
      return;
    }
    const result = await get<InspectionObject>(`/${factoryId.value}/processing/quality/inspection-object`, {
      params: { type, number },
    });
    if (request !== objectRequest) return;
    if (!result.success || !result.data?.id || result.data.type !== type) {
      throw new Error(result.message || t('quality.inspectionStage.objectRequired'));
    }
    selectedObject.value = result.data;
  } catch (error) {
    if (request === objectRequest) ElMessage.error(error instanceof Error ? error.message : t('quality.inspectionStage.objectRequired'));
  } finally {
    if (request === objectRequest) lookingUpObject.value = false;
  }
}

async function loadStandards() {
  const request = ++standardRequest;
  standardLoading.value = true;
  standardOptions.value = [];
  selectedStandardId.value = '';
  standardError.value = '';
  try {
    const result = await get<InspectionStandardOption[]>(`/${factoryId.value}/quality-check-items/enabled`);
    if (request !== standardRequest) return;
    if (!result.success || !Array.isArray(result.data)) throw new Error(t('quality.inspectionStage.standardLoadError'));
    standardOptions.value = result.data;
  } catch (error) {
    if (request === standardRequest) standardError.value = error instanceof Error ? error.message : t('quality.inspectionStage.standardLoadError');
  } finally {
    if (request === standardRequest) standardLoading.value = false;
  }
}

function changeEntryStage(stage: InspectionStage) {
  entryStage.value = stage;
  objectType.value = objectsByStage[stage][0];
  invalidateObject();
  invalidateDynamicRequest();
  dialogForm.value.batchId = stage === 'IN_PROCESS' ? scopedBatchId.value : '';
  if (!entryIsProduction.value) void loadStandards();
  if (!entryIsProduction.value) void loadObjectCandidates();
}

// 已填写的抽样数是总数；编辑合格/不合格只平衡另一结果，不反改抽样数。
// 尚未填抽样数时仍支持由两种结果计算总数；超量保留原输入并由提交校验拦截。

function onSampleChange(v: number | null | undefined) {
  if (v == null) return;
  const sample = Number(v);
  if (!isFinite(sample) || sample < 0) return;
  const pass = dialogForm.value.passCount;
  const fail = dialogForm.value.failCount;
  if (pass != null) {
    dialogForm.value.failCount = sampleAmount(Math.max(0, sample - Number(pass)));
  } else if (fail != null) {
    dialogForm.value.passCount = sampleAmount(Math.max(0, sample - Number(fail)));
  }
}

function onPassChange(v: number | null | undefined) {
  if (v == null) return;
  const pass = Number(v);
  if (!isFinite(pass) || pass < 0) return;
  const sample = dialogForm.value.sampleSize;
  const fail = dialogForm.value.failCount;
  if (sample != null) {
    dialogForm.value.failCount = sampleAmount(Math.max(0, Number(sample) - pass));
  } else if (sample == null && fail != null) {
    dialogForm.value.sampleSize = sampleAmount(pass + Number(fail));
  }
}

function onFailChange(v: number | null | undefined) {
  if (v == null) return;
  const fail = Number(v);
  if (!isFinite(fail) || fail < 0) return;
  const sample = dialogForm.value.sampleSize;
  const pass = dialogForm.value.passCount;
  if (sample != null) {
    dialogForm.value.passCount = sampleAmount(Math.max(0, Number(sample) - fail));
  } else if (sample == null && pass != null) {
    dialogForm.value.sampleSize = sampleAmount(Number(pass) + fail);
  }
}

// UX1 (2026-07-05 F006 现场确认): el-input-number 底层 <input> 聚焦时不会全选已有内容 —
// 用户点回一个已有数值的字段重新输入(如把 "10" 改成别的数)时, 新数字会插入光标处而非替换,
// 两次 "10" 会拼成 DOM 文本 "1010", 失焦后按该文本解析成 1010 (而非用户预期的 10),
// 触发"剩余 1000 件未分类"这类困惑报错(依据本仓 fool-proof-design.md: 仓管/质检员操作
// 不应依赖用户自己先清空再输入)。修复: 聚焦时 select() 全选原值, 使任何后续输入直接替换。
function selectAllOnFocus(e: FocusEvent) {
  (e.target as HTMLInputElement | null)?.select();
}

// 派生显示: 是否一致 + 提示文案
// Issue #825 fix (2026-05-17): under-balance (sum<sample) was previously ok:true
// with informational "剩余 N 件" message — user could still submit incomplete
// inspections, leaving data integrity gap (实际抽样数 != 报告的抽样数).
// Now blocks submit with sticky-style toast prompting user to fill remaining
// or reduce sampleSize. Matches over-balance (sum>sample) behavior introduced
// in #745. Customer expects 强制平衡 (May 7 data-integrity discussion spirit).
const balanceStatus = computed<{ ok: boolean; msg: string }>(() => {
  const s = dialogForm.value.sampleSize;
  const p = dialogForm.value.passCount;
  const f = dialogForm.value.failCount;
  if (countSampleUnit.value && [s, p, f].some(v => v != null && !Number.isInteger(v))) {
    return { ok: false, msg: '计数单位仅支持整数，请重新填写抽样量、合格量和不合格量' };
  }
  if (s == null || p == null || f == null) {
    return { ok: true, msg: '填入任意两个,第三个自动计算' };
  }
  const sum = sampleAmount(Number(p) + Number(f));
  if (sum > Number(s)) {
    return { ok: false, msg: `合格 ${p} + 不合格 ${f} = ${sum} > 抽样 ${s} (请调整)` };
  }
  if (sum < Number(s)) {
    return { ok: false, msg: `请填满合格+不合格数 (剩余 ${sampleAmount(Number(s) - sum)} ${dialogForm.value.sampleUnit}未分类)` };
  }
  return { ok: true, msg: '数字一致' };
});

// 详情抽屉
const detailVisible = ref(false);
const detailData = ref<TableRow | null>(null);

function isPassResult(result: unknown): boolean {
  return result === 'PASS' || result === 'PASSED';
}

function resultColor(result: unknown) {
  return badgeColor(isPassResult(result) ? 'success' : (result === 'CONDITIONAL' ? 'warning' : 'danger'));
}

function getResultLabel(row: TableRow): string {
  const result = row.result;
  if (isPassResult(result)) return '合格';
  if (result === 'CONDITIONAL') return row.inspectionStage != null && row.productionBatchId == null
    ? t('quality.inspectionStage.conditionalResult') : '有条件放行';
  if (result === 'PENDING') return '待检';
  if (result === 'FAIL' || result === 'FAILED') return '不合格';
  return String(result ?? '-');
}

let contextRequest = 0;
let listRequest = 0;
watch(() => [route.query.batchId, factoryId.value], async () => {
  const requestId = ++contextRequest;
  scopedBatch.value = null;
  scopedBatchId.value = '';
  contextLoading.value = false;
  contextError.value = '';
  tableData.value = [];
  stageFilter.value = 'ALL';
  stageCounts.value = {};
  pagination.value.total = 0;
  pagination.value.page = 1;
  searchKeyword.value = '';
  filterResult.value = '';
  batchNos.value = [];
  dateKey.value = '';
  dateRange.value = null;
  dialogVisible.value = false;
  invalidateDynamicRequest();
  invalidateObject();
  standardRequest++;
  if (!hasBatchContext.value) {
    void loadData();
    return;
  }
  const id = route.query.batchId;
  if (typeof id !== 'string' || !/^[1-9]\d*$/.test(id) || !factoryId.value) {
    contextError.value = '批次信息无效，请从批次追溯页面重新进入';
    return;
  }
  contextLoading.value = true;
  try {
    const response = await get<TableRow>(`/${factoryId.value}/processing/batches/${encodeURIComponent(id)}`);
    if (requestId !== contextRequest) return;
    if (!response.success || !response.data || String(response.data.id) !== id) {
      throw new Error(response.message || '未找到当前工厂的生产批次');
    }
    scopedBatchId.value = id;
    scopedBatch.value = response.data;
    await loadData();
  } catch (error) {
    if (requestId === contextRequest) contextError.value = error instanceof Error ? error.message : '批次读取失败，请重试';
  } finally {
    if (requestId === contextRequest) contextLoading.value = false;
  }
}, { immediate: true });

async function loadData() {
  if (!factoryId.value) return;
  if (hasBatchContext.value && !scopedBatch.value) return;

  loading.value = true;
  const currentContext = contextRequest;
  const request = ++listRequest;
  try {
    if (!hasBatchContext.value) {
      summaryRequest.value = {
        filterConditions: {
          ...(filterResult.value ? { result: filterResult.value } : {}),
          ...(searchKeyword.value ? { keyword: searchKeyword.value } : {}),
          ...(batchNos.value.length ? { batchNos: [...batchNos.value] } : {}),
        },
        dateFrom: dateRange.value?.from,
        dateTo: dateRange.value?.to,
      };
    }
    const response = await get<{
      content: TableRow[];
      totalElements: number;
      stageCounts?: typeof stageCounts.value;
    }>(`/${factoryId.value}/processing/quality/inspections`, {
      params: {
        page: pagination.value.page,
        size: pagination.value.size,
        keyword: searchKeyword.value || undefined,
        batchId: scopedBatchId.value || undefined,
        result: filterResult.value || undefined,
        batchNos: batchNos.value.length ? batchNos.value.join(',') : undefined,
        stage: stageFilter.value === 'ALL' ? undefined : stageFilter.value,
        includeStageCounts: true,
        dateFrom: dateRange.value?.from,
        dateTo: dateRange.value?.to
      }
    });
    if (currentContext !== contextRequest || request !== listRequest) return;
    if (response.success && response.data) {
      tableData.value = response.data.content || [];
      pagination.value.total = response.data.totalElements || 0;
      stageCounts.value = response.data.stageCounts ?? {};
    } else if (response.success === false) {
      ElMessage.error(response.message || t('quality.inspections_list.message_c3179becd1a4'));
    }
  } catch (error) {
    // Interceptor already shows specific sticky toast for ApiError.
    console.error('加载失败:', error);
  } finally {
    if (currentContext === contextRequest && request === listRequest) loading.value = false;
  }
}

function handleSearch() {
  pagination.value.page = 1;
  loadData();
}

function handleRefresh() {
  searchKeyword.value = '';
  filterResult.value = '';
  batchNos.value = [];
  dateKey.value = '';
  dateRange.value = null;
  batchNoSearchRef.value?.clearAll();
  pagination.value.page = 1;
  loadData();
}

function handlePageChange(page: number) {
  pagination.value.page = page;
  loadData();
}

function handleSizeChange(size: number) {
  pagination.value.size = size;
  pagination.value.page = 1;
  loadData();
}

function handleCreate() {
  if (hasBatchContext.value && !scopedBatch.value) return;
  invalidateDynamicRequest();
  dialogForm.value = { batchId: scopedBatchId.value, sampleSize: null, sampleUnit: '个', passCount: null, failCount: null, result: '', notes: '', customFields: {} as TableRow };
  const stage = stageFilter.value;
  changeEntryStage(hasBatchContext.value || stage === 'ALL' || stage === 'UNASSIGNED' ? 'IN_PROCESS' : stage);
  dialogVisible.value = true;
}

function invalidateDynamicRequest(): void {
  dynamicRequest += 1;
  dynamicFormLoading.value = false;
  dynamicForm.value = null;
  dynamicFormError.value = '';
}

async function loadDynamicForm(batchId: string): Promise<void> {
  const requestId = ++dynamicRequest;
  dynamicForm.value = null;
  dynamicFormError.value = '';
  if (!batchId || !factoryId.value) return;
  dynamicFormLoading.value = true;
  try {
    const response = await get<DynamicQualityForm>(
      `/${factoryId.value}/processing/batches/${encodeURIComponent(batchId)}/quality-form`,
      { params: { allowUnconfigured: true } },
    );
    if (requestId !== dynamicRequest) return;
    if (!response.success || !response.data) {
      throw new Error(response.message || '当前批次质检标准读取失败，请重试');
    }
    if (String(response.data.batchId) !== String(batchId) || !response.data.standardRevision || !Array.isArray(response.data.items)) {
      throw new Error('当前批次质检标准响应无效，请重试');
    }
    // An explicitly empty standard keeps the existing generic form. Any load
    // error remains blocking so a stale/unknown standard can never silently
    // fall back to the legacy POST path.
    dynamicForm.value = response.data.items.length > 0 ? response.data : null;
  } catch (error) {
    if (requestId !== dynamicRequest) return;
    dynamicFormError.value = error instanceof Error ? error.message : '质检标准读取失败，请重试';
  } finally {
    if (requestId === dynamicRequest) dynamicFormLoading.value = false;
  }
}

watch(() => [dialogVisible.value, dialogForm.value.batchId, factoryId.value], ([visible, batchId]) => {
  if (visible && entryIsProduction.value && typeof batchId === 'string' && batchId) void loadDynamicForm(batchId);
  else invalidateDynamicRequest();
}, { flush: 'post' });

function changeObjectType(type: InspectionObjectType) {
  objectType.value = type;
  invalidateObject();
  void loadObjectCandidates();
}

function retryDynamicForm(): void {
  if (dialogForm.value.batchId) void loadDynamicForm(dialogForm.value.batchId);
}

function closeDynamicDialog(): void {
  dialogVisible.value = false;
  invalidateDynamicRequest();
}

function onDynamicSubmitted(_response: DynamicQualitySubmitResponse): void {
  ElMessage.success(t('quality.inspections_list.message_6831c3d43d0a'));
  closeDynamicDialog();
  void loadData();
}

async function submitCreateForm() {
  if (submitting.value || !factoryId.value) return;
  if (entryIsProduction.value && !dialogForm.value.batchId) {
    ElMessage.warning(t('quality.inspections_list.message_87aa4082ca86'));
    return;
  }
  if (!entryIsProduction.value && !selectedObject.value) {
    ElMessage.warning(t('quality.inspectionStage.objectRequired'));
    return;
  }
  if (!entryIsProduction.value && !selectedStandard.value) {
    ElMessage.warning(t('quality.inspectionStage.standardRequired'));
    return;
  }
  if (!dialogForm.value.sampleSize || dialogForm.value.sampleSize <= 0) {
    ElMessage.warning(t('quality.inspections_list.message_c939073bafef'));
    return;
  }
  if (!balanceStatus.value.ok) {
    // Issue #825 fix (2026-05-17): use .error (globally overridden to sticky
    // duration:0 + showClose in main.ts) so user can't dismiss accidentally
    // while still reading the count. .warning auto-dismisses in 3s and the
    // 剩余 N 数字 was easy to miss.
    ElMessage.error(balanceStatus.value.msg);
    return;
  }
  if (!dialogForm.value.result) {
    ElMessage.warning(t('quality.inspections_list.message_2f97060a7ab2'));
    return;
  }
  submitting.value = true;
  try {
    const body: TableRow = {
      sampleSize: dialogForm.value.sampleSize,
      sampleUnit: dialogForm.value.sampleUnit,
      passCount: dialogForm.value.passCount,
      failCount: dialogForm.value.failCount,
      result: dialogForm.value.result,
      notes: dialogForm.value.notes || undefined,
      customFields: dialogForm.value.customFields,
    };
    if (entryIsProduction.value) {
      Object.assign(body, productionSelection.value);
    } else if (selectedObject.value && selectedStandard.value) {
      body.inspectionStage = entryStage.value;
      body.inspectionObjectType = selectedObject.value.type;
      body.inspectionObjectId = selectedObject.value.id;
      body.standardItemId = selectedStandard.value.id;
      body.standardItemVersion = selectedStandard.value.version;
    }
    const query = entryIsProduction.value ? `?batchId=${encodeURIComponent(dialogForm.value.batchId)}` : '';
    const response = await post(
      `/${factoryId.value}/processing/quality/inspections${query}`,
      body
    );
    if (response.success) {
      ElMessage.success(t('quality.inspections_list.message_17e4761576b7'));
      dialogVisible.value = false;
      loadData();
    } else {
      ElMessage.error(response.message || t('quality.inspections_list.message_7e6a71efbf63'));
    }
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : t('quality.inspections_list.message_2bd59cb742b0'));
  } finally {
    submitting.value = false;
  }
}

function showDetail(row: TableRow) {
  detailData.value = row;
  detailVisible.value = true;
}
function reviewException(row: TableRow) {
  if (row.productionBatchId == null) return;
  void router.push({ path: '/quality/disposition', query: { batchId: String(row.productionBatchId), inspectionId: String(row.id) } });
}

function registerDefect(row: TableRow) {
  if (!row.id) return;
  void router.push({ path: '/quality/defects', query: { inspectionId: String(row.id) } });
}
</script>

<template>
  <CanvasAwareWrapper module-code="quality_inspection">
  <div class="page-wrapper">
    <UAlert v-if="contextError" :title="contextError" color="error" variant="subtle" icon="i-lucide-circle-alert" class="mb-3" />
    <UAlert v-else-if="scopedBatch" :title="`当前批次：${scopedBatch.batchNumber} · ${scopedBatch.productName || ''}`" color="info" variant="subtle" class="mb-3">
      <template #description>
        {{ t('quality.inspections_list.text_775d6f430260') }}
        <UButton color="primary" variant="link" size="xs" @click="returnToTrace">{{ t('quality.inspections_list.action_dddb620e1a0b') }}</UButton>
      </template>
    </UAlert>
    <section class="cs-card">
      <header class="cs-card-head">
        <img :src="iconVision" alt="" class="head-icon" width="40" height="40">
        <h2>{{ t(props.analysisOnly ? 'common.smartBiNav.qualityResults' : 'quality.inspections_list.text_a15c483dcbbc') }}</h2>
        <span class="count">{{ t('quality.inspections_list.text_16a6dcbdfef7') }} {{ pagination.total }} {{ t('quality.inspections_list.text_6016bf63b0ff') }}</span>
        <span class="spacer" />
        <UButton v-if="canWrite" icon="i-lucide-plus" :disabled="contextLoading || !!contextError" @click="handleCreate">{{ t('quality.inspections_list.action_4ef4873f2698') }}</UButton>
      </header>

      <div class="stage-navigation">
        <UTabs :model-value="stageFilter" :items="stageTabs" :content="false" variant="link"
          data-testid="inspection-stage-tabs" @update:model-value="changeStage($event as InspectionStageFilter)" />
        <UButton v-if="stageFilter === 'IN_PROCESS'" variant="outline" icon="i-lucide-clipboard-check"
          data-testid="inspection-first-article" @click="router.push({ name: 'QualityFirstArticle' })">
          {{ t('quality.inspectionStage.firstArticle') }}
        </UButton>
      </div>

      <div class="filters">
        <UInput
          v-model="searchKeyword"
          icon="i-lucide-search"
          :placeholder="t('quality.inspections_list.placeholder_1625993637e0')"
          class="w-70"
          @keyup.enter="handleSearch"
        />
        <CsBatchNoSearch ref="batchNoSearchRef" :label="t('quality.inspections_list.label_cb5386f1a98a')" :on-search="searchBatchNos" @clear="clearBatchNos" />
        <CsRelativeDate v-model="dateKey" @change="onDateChange" />
        <USelect v-model="filterResult" :items="RESULT_ITEMS" :placeholder="t('quality.inspections_list.placeholder_a63cd6a7f26f')" class="w-40" />
        <UButton icon="i-lucide-search" @click="handleSearch">{{ t('quality.inspections_list.action_44ce7ae909bb') }}</UButton>
        <UButton color="neutral" variant="outline" icon="i-lucide-rotate-ccw" @click="handleRefresh">{{ t('quality.inspections_list.action_cb5d682bac3d') }}</UButton>
      </div>

      <UTable :data="tableData" :columns="columns" :loading="loading" class="cs-table">
        <template #empty><div class="cs-empty-art"><img :src="imgVision" alt="" width="280" class="art-main"><span>{{ t(props.analysisOnly ? 'common.smartBiNav.noQualityResults' : 'quality.inspections_list.text_497c85690c4c') }}</span></div></template>
        <!-- 质检编号 = 后端业务编号 QI-YYYYMMDD-NNNN; 没有时显示「未编号」, ⛔ 不截内部 UUID 冒充编号 -->
        <template #id-cell="{ row }"><span :class="hasInspectionNumber(row.original) ? 'mono' : 'unnumbered'">{{ inspectionNumberLabel(row.original) }}</span></template>
        <template #stage-cell="{ row }">{{ t(`quality.inspectionStage.${row.original.inspectionStage ?? 'UNASSIGNED'}`) }}</template>
        <template #batchNumber-cell="{ row }">{{ row.original.inspectionObjectNumber || row.original.batchNumber || '—' }}</template>
        <template #standardVersion-cell="{ row }">
          <span :title="readStandardVersions(row.original.standardSnapshot).join(' · ')">
            {{ readStandardVersions(row.original.standardSnapshot).join(' · ') || '—' }}
          </span>
        </template>
        <!--
          原来这一列叫「质检员ID」且直接显示数字主键 —— 给用户看数据库标识。
          后端已补 inspectorName(解析不出时为 null, 不编造假名字), 这里优先显示姓名,
          回落到 ID 时带上「#」前缀, 让人一眼看出这是编号不是名字。
        -->
        <template #inspector-cell="{ row: { original: row } }">
          {{ row.inspectorName || (row.inspectorId != null ? `#${row.inspectorId}` : '-') }}
        </template>
        <template #sampleSize-cell="{ row }">{{ row.original.sampleSize ?? '-' }}{{ row.original.sampleUnit ? ` ${row.original.sampleUnit}` : '' }}</template>
        <template #result-cell="{ row }">
          <UBadge :color="resultColor(row.original.result)" variant="soft">{{ getResultLabel(row.original) }}</UBadge>
        </template>
        <template #passRate-cell="{ row }">{{ row.original.passRate != null ? Number(row.original.passRate).toFixed(1) + '%' : '-' }}</template>
        <template #actions-cell="{ row }">
          <UButton color="primary" variant="link" size="xs" @click="showDetail(row.original)">{{ t('quality.inspections_list.action_a748cc074f78') }}</UButton>
          <UButton v-if="canWrite && (row.original.inspectionStage == null || row.original.productionBatchId != null) && (['FAIL', 'FAILED', 'CONDITIONAL'].includes(String(row.original.result)) || canReviewPassingReinspection(scopedBatch, row.original))" color="primary" variant="link" size="xs" @click="reviewException(row.original)">{{ row.original.result === 'PASS' ? t('quality.inspections_list.text_b2466980d70e') : t('quality.inspections_list.text_a08bacb58944') }}</UButton>
          <UButton v-if="canWrite && row.original.id" color="warning" variant="link" size="xs" @click="registerDefect(row.original)">{{ t('quality.inspections_list.action_bdd7738008f7') }}</UButton>
        </template>
      </UTable>

      <TableFooter v-if="!hasBatchContext && stageFilter === 'ALL'"
        :stats="footerStats"
        :loading="footerLoading"
        :show-export="false"
        @ai-analyze="() => ElMessage.info({ message: `AI 分析 (待接 SmartBI): 分析当前质检${formatSummaryForAI(footerSummary)}`, duration: 8000, showClose: true })"
      />

      <div class="pager">
        <USelect :model-value="pagination.size" :items="PAGE_SIZE_ITEMS" class="w-32" @update:model-value="(v: number) => handleSizeChange(Number(v))" />
        <UPagination :page="pagination.page" :items-per-page="pagination.size" :total="pagination.total" show-edges :sibling-count="1" @update:page="handlePageChange" />
      </div>
    </section>

    <!-- 新建质检对话框 -->
    <CompatDialog v-model="dialogVisible" :title="t('quality.inspections_list.title_0ca93120e613')" width="560px" :close-on-click-modal="false">
      <CompatForm :model="dialogForm" label-width="90px">
        <CompatFormItem :label="t('quality.inspectionStage.stage')" required>
          <CompatSelect :model-value="entryStage" :disabled="hasBatchContext || submitting" style="width: 100%"
            data-testid="inspection-entry-stage" @update:model-value="changeEntryStage">
            <CompatOption v-for="stage in inspectionStages" :key="stage" :value="stage" :label="t(`quality.inspectionStage.${stage}`)" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem v-if="entryIsProduction" :label="t('quality.inspectionStage.PRODUCTION_BATCH')" required>
          <CompatSelect v-if="scopedBatch" v-model="dialogForm.batchId" disabled style="width: 100%">
            <CompatOption :value="scopedBatchId" :label="[scopedBatch.batchNumber || scopedBatchId, scopedBatch.productName].filter(Boolean).join(' - ')" />
          </CompatSelect>
          <ProductionBatchPicker v-else-if="!hasBatchContext && dialogVisible" v-model="dialogForm.batchId"
            class="w-full" :factory-id="factoryId" :disabled="dynamicFormLoading || submitting">
            <template #empty>
              <UpstreamMissingHint :description="t('quality.inspections_list.description_45bebe6ffe37')" target-module="production" require-write action-text="去生产管理" contact-text="请联系生产部门先开工生产批次" @action="goCreate('/production/plans')" />
            </template>
          </ProductionBatchPicker>
        </CompatFormItem>
        <template v-else>
          <CompatFormItem :label="t('quality.inspectionStage.objectType')" required>
            <CompatSelect v-if="objectTypes.length > 1" :model-value="objectType" @update:model-value="changeObjectType" :disabled="submitting" style="width: 100%" data-testid="inspection-object-type">
              <CompatOption v-for="type in objectTypes" :key="type" :value="type" :label="t(`quality.inspectionStage.${type}`)" />
            </CompatSelect>
            <span v-else>{{ t(`quality.inspectionStage.${objectType}`) }}</span>
          </CompatFormItem>
          <CompatFormItem :label="t('quality.inspectionStage.object')" required>
            <CompatSelect :key="entryStage + objectType" v-model="selectedCandidateId" filterable :filter-method="searchObjectCandidates" :loading="objectCandidatesLoading" :disabled="submitting"
              :placeholder="t('quality.inspectionStage.selectObject')" style="width: 100%" data-testid="inspection-object-picker">
              <CompatOption v-for="object in visibleCandidates" :key="object.id" :value="object.id" :label="object.number" />
            </CompatSelect>
            <div class="object-exact-lookup">
              <CompatInput v-model="objectNumber" @update:model-value="clearSelection" :placeholder="t('quality.inspectionStage.objectPlaceholder')" :disabled="submitting" data-testid="inspection-object-number" />
              <UButton :loading="lookingUpObject" :disabled="!objectNumber.trim() || submitting" data-testid="inspection-object-lookup" @click="lookUpObject">{{ t('quality.inspectionStage.lookup') }}</UButton>
            </div>
            <span v-if="objectCandidatesError" class="object-error" role="alert">{{ objectCandidatesError }}</span>
            <CompatTag v-if="selectedObject" type="success" class="mt-2" data-testid="inspection-object-selected">
              {{ selectedObject.number }}
            </CompatTag>
          </CompatFormItem>
          <CompatFormItem :label="t('quality.inspectionStage.standard')" required>
            <CompatSelect v-model="selectedStandardId" filterable :loading="standardLoading" :disabled="submitting"
              :placeholder="t('quality.inspectionStage.standardRequired')" style="width: 100%" data-testid="inspection-entry-standard">
              <CompatOption v-for="item in standardOptions" :key="item.id" :value="item.id"
                :label="`${item.itemCode} · ${item.itemName} · v${item.version}`" />
            </CompatSelect>
            <UButton variant="link" color="primary" :disabled="standardLoading || submitting" @click="loadStandards">
              {{ t('quality.inspectionStage.reloadStandard') }}
            </UButton>
            <span v-if="standardError" role="alert">{{ standardError }}</span>
          </CompatFormItem>
        </template>
        <template v-if="dynamicFormLoading">
          <CompatAlert :title="t('quality.inspections_list.title_739921225c80')" type="info" :closable="false" show-icon />
          <div class="dynamic-loading" role="status">{{ t('quality.inspections_list.text_2268b107f41d') }}</div>
        </template>
        <template v-else-if="dynamicFormError">
          <CompatAlert :title="dynamicFormError" type="error" :closable="false" show-icon />
          <div class="dynamic-error-actions">
            <span>{{ t('quality.inspections_list.text_fc09b183b58a') }}</span>
            <UButton color="primary" @click="retryDynamicForm">{{ t('quality.inspections_list.action_28b82ae4d24f') }}</UButton>
          </div>
        </template>
        <DynamicQualityInspectionForm
          v-else-if="dynamicForm && hasDynamicItems(dynamicForm)"
          :factory-id="factoryId"
          :batch-id="dialogForm.batchId"
          :batch-number="scopedBatch?.batchNumber"
          :product-name="scopedBatch?.productName"
          :form="dynamicForm"
          :stage-selection="productionSelection"
          @submitted="onDynamicSubmitted"
          @cancel="closeDynamicDialog"
        />
        <template v-else>
        <CompatAlert v-if="entryIsProduction" :title="t('quality.inspections_list.title_2ee100ce9a13')" type="info" :closable="false" />
        <CompatAlert v-else :title="t('quality.inspectionStage.samplingPrompt')" type="info" :closable="false" />
        <!-- Issue #745: 抽样/合格/不合格 联动自动平衡 - 填两个第三自动算 -->
        <CompatFormItem :label="t('quality.inspectionStage.sampleAmount')" required>
          <div class="sample-input-row">
            <CompatInputNumber
              v-model="dialogForm.sampleSize"
              :min="0"
              :precision="countSampleUnit ? 0 : 2"
              :step="countSampleUnit ? 1 : 0.01"
              :controls="false"
              style="width: 100%"
              @change="onSampleChange"
              @focus="selectAllOnFocus" />
            <CompatSelect v-model="dialogForm.sampleUnit" :aria-label="t('quality.inspectionStage.sampleUnit')" style="width: 120px" data-testid="inspection-sample-unit">
              <CompatOption v-for="unit in ['个', '件', 'kg', 'g', 't', 'L', 'mL']" :key="unit" :value="unit" :label="unit" />
            </CompatSelect>
          </div>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.inspections_list.label_450bbcf1e258')" required>
          <CompatInputNumber
            v-model="dialogForm.passCount"
            :precision="countSampleUnit ? 0 : 2"
            :step="countSampleUnit ? 1 : 0.01"
            :min="0"
            :controls="false"
            style="width: 100%"
            @change="onPassChange"
            @focus="selectAllOnFocus" />
        </CompatFormItem>
        <CompatFormItem :label="t('quality.inspections_list.label_92d2d8468286')" required>
          <CompatInputNumber
            v-model="dialogForm.failCount"
            :precision="countSampleUnit ? 0 : 2"
            :step="countSampleUnit ? 1 : 0.01"
            :min="0"
            :controls="false"
            style="width: 100%"
            @change="onFailChange"
            @focus="selectAllOnFocus" />
        </CompatFormItem>
        <CompatFormItem label=" ">
          <CompatTag
            :type="balanceStatus.ok ? 'success' : 'danger'"
            effect="plain"
            size="small">
            {{ balanceStatus.msg }}
          </CompatTag>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.inspections_list.label_c59621c4d522')" required>
          <CompatSelect v-model="dialogForm.result" :placeholder="t('quality.inspections_list.placeholder_d59ee3ebe458')" style="width: 100%" data-testid="inspection-result">
            <CompatOption :label="t('quality.inspections_list.label_c84ad61b176d')" value="PASS" />
            <CompatOption :label="t('quality.inspections_list.label_08f69e042710')" value="FAIL" />
            <CompatOption v-if="!entryIsProduction" :label="t('quality.inspectionStage.conditionalResult')" value="CONDITIONAL" />
            <CompatOption :label="t('quality.inspections_list.label_aea752c02b4a')" value="PENDING" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.inspections_list.label_daede9881787')">
          <CompatInput v-model="dialogForm.notes" type="textarea" :rows="2" />
        </CompatFormItem>
        <CanvasDynamicFields v-model="dialogForm.customFields" module-code="quality_inspection" />
        </template>
      </CompatForm>
      <template v-if="!dynamicDialogMode" #footer>
        <UButton color="neutral" variant="outline" @click="dialogVisible = false">{{ t('quality.inspections_list.action_2cd0f3be8738') }}</UButton>
        <UButton color="primary" :loading="submitting" :disabled="!entryIsProduction && !selectedObject" @click="submitCreateForm">{{ t('quality.inspections_list.action_fac2a67ad878') }}</UButton>
      </template>
    </CompatDialog>

    <!-- 详情抽屉 -->
    <USlideover
      v-model:open="detailVisible"
      side="right"
      :title="t('quality.inspections_list.title_9450dd439888')"
      :description="t('quality.inspections_list.description_ff1acc77e48a')"
      :ui="{ content: 'cs-insp-slide', description: 'sr-only' }"
    >
      <template #body>
        <dl v-if="detailData" class="detail">
          <div><dt>{{ t('quality.inspections_list.text_07ca68caa9c3') }}</dt><dd :class="hasInspectionNumber(detailData) ? 'mono' : 'unnumbered'">{{ inspectionNumberLabel(detailData) }}</dd></div>
          <div><dt>{{ t('quality.inspectionStage.stage') }}</dt><dd>{{ t(`quality.inspectionStage.${detailData.inspectionStage ?? 'UNASSIGNED'}`) }}</dd></div>
          <div><dt>{{ t('quality.inspectionStage.object') }}</dt><dd>{{ detailData.inspectionObjectNumber || detailData.batchNumber || '—' }}</dd></div>
          <div><dt>{{ t('quality.inspectionStage.version') }}</dt><dd>{{ readStandardVersions(detailData.standardSnapshot).join(' · ') || '—' }}</dd></div>
          <div><dt>{{ t('quality.inspections_list.text_7d432cf3863b') }}</dt><dd>{{ detailData.productName || t('quality.inspections_list.text_756762e293f2') }}</dd></div>
          <div><dt>{{ t('quality.inspections_list.text_648cd106a0b7') }}</dt><dd>{{ t('quality.inspections_list.text_bf1ba3fb40cc') }}</dd></div>
          <div><dt>{{ t('quality.inspections_list.text_daede9881787') }}</dt><dd>{{ detailData.notes || '-' }}</dd></div>
          <div><dt>{{ t('quality.inspections_list.text_c4eda86e5406') }}</dt><dd>{{ detailData.sampleSize ?? '-' }}{{ detailData.sampleUnit ? ` ${detailData.sampleUnit}` : '' }}</dd></div>
          <div>
            <dt>{{ t('quality.inspections_list.text_648ae1b65ca6') }}</dt>
            <dd>{{ detailData.inspectorName || (detailData.inspectorId != null ? `#${detailData.inspectorId}` : '-') }}</dd>
          </div>
          <div>
            <dt>{{ t('quality.inspections_list.text_a63cd6a7f26f') }}</dt>
            <dd><UBadge :color="resultColor(detailData.result)" variant="soft">{{ getResultLabel(detailData) }}</UBadge></dd>
          </div>
          <div><dt>{{ t('quality.inspections_list.text_337717173807') }}</dt><dd>{{ detailData.qualityGrade || '-' }}</dd></div>
          <div><dt>{{ t('quality.inspections_list.text_0e152f6ab5d4') }}</dt><dd>{{ detailData.passRate != null ? Number(detailData.passRate).toFixed(1) + '%' : '-' }}</dd></div>
          <div><dt>{{ t('quality.inspections_list.text_ce2e2c5dd676') }}</dt><dd>{{ detailData.inspectionDate || '-' }}</dd></div>
        </dl>
      </template>
    </USlideover>
  </div>
  </CanvasAwareWrapper>
</template>

<style scoped>
.page-wrapper { padding: var(--cs-space-4); width: 100%; }
.head-icon { flex: none; object-fit: contain; }
.cs-card-head h2 { margin: 0; font-size: var(--cs-type-title); font-weight: 650; color: var(--cs-text); }
.count { color: var(--cs-muted); font-size: var(--cs-font-small); font-weight: 400; }
.spacer { flex: 1; }
.filters { display: flex; gap: var(--cs-space-3); align-items: center; flex-wrap: wrap; padding: var(--cs-space-4) var(--cs-space-5); }
.stage-navigation { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: var(--cs-space-2); padding-inline: var(--cs-space-5); }
.pager { display: flex; justify-content: flex-end; align-items: center; gap: var(--cs-space-3); padding: var(--cs-space-4) var(--cs-space-5); border-top: 1px solid var(--cs-border); }
.sample-input-row { display: flex; gap: 8px; align-items: center; }
.sample-input-row > :first-child { flex: 1; }
.object-exact-lookup { display: flex; gap: 8px; margin-top: 8px; }
.object-exact-lookup > :first-child { flex: 1; }
.object-error { display: block; margin-top: 6px; color: var(--el-color-danger); font-size: 12px; }
.detail { display: grid; gap: var(--cs-space-3); margin: 0; }
.mono { font-variant-numeric: tabular-nums; white-space: nowrap; }
.unnumbered, .detail dd.unnumbered { color: var(--cs-muted); white-space: nowrap; }
.detail > div { display: grid; grid-template-columns: 96px 1fr; gap: var(--cs-space-3); padding-bottom: var(--cs-space-2); border-bottom: 1px solid var(--cs-border); }
.detail dt { color: var(--cs-muted); font-size: var(--cs-font-small); }
.detail dd { margin: 0; color: var(--cs-text); }
</style>
<style>
.cs-insp-slide { width: 100%; max-width: min(460px, 92vw) !important; }
</style>
