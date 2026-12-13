<script setup lang="ts">
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * 工序首检 (原型统一 E 线 BL17; 设计 docs/specs/process-first-article-inspection-design.md)。
 * 三个页签: 工序首检 (要首检的工序任务 + 首检状态) / 首检单 / 首检标准; 顶部是本厂首检开关 (默认关)。
 * 写操作一律「预览 → 确认」: 存标准、判定先调服务端 preview, 送检 / 作废 / 改开关先在确认层里写明会发生什么。
 * 按钮只是方便; 谁能判定以服务端 @RequirePermission 为准 (质量写权限), 被拒时把服务端原话显示出来。
 * 组件全部 Nuxt UI + --cs-*; 错误提示用 ElMessage (命令式服务)。
 */
import { computed, onMounted, ref } from 'vue';

import type { CsTableColumn as TableColumn, CsTabItem as TabsItem } from '@/types/csTable';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { getActiveWorkProcesses, type WorkProcessItem } from '@/api/processProduction';
import {
  deactivateStandard, getInspection, getPolicy, judgeInspection, listInspections, listStandards, listTasks,
  previewJudge, previewStandard, requestInspection, saveStandard, STATUS_COLOR,
  TASK_FA_COLOR, updatePolicy, voidInspection,
  type FirstArticleMode, type FirstArticleStatus, type InspectionView, type JudgePreview, type PolicyView,
  type StandardPreview, type StandardRequest, type StandardView, type TaskRow, type Verdict,
} from '@/api/firstArticle';
import { buildResults, draftsToItems, emptyDraft, itemToDraft, rowActions, type ItemDraft } from './firstArticleForm';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId || '');
const canJudge = computed(() => permissionStore.canWrite('quality'));
const canRequest = computed(() => permissionStore.canWrite('production') || permissionStore.canWrite('quality'));
const canEditPolicy = computed(() => ['factory_super_admin', 'permission_admin'].includes(String(authStore.currentRole || '')));

function errorText(e: unknown, fallback: string) {
  return e instanceof Error && e.message ? e.message : fallback;
}
function time(v: string | null | undefined) {
  return v ? v.replace('T', ' ').slice(0, 16) : '—';
}

// ==================== 开关 ====================
const policy = ref<PolicyView | null>(null);
const policyFailed = ref(false);
const modeDraft = ref<FirstArticleMode>('OFF');
const policyConfirm = ref(false);
const MODE_LABEL = {
  get OFF() { return t('quality.firstArticle.off'); },
  get WARN() { return t('quality.firstArticle.warn'); },
  get BLOCK() { return t('quality.firstArticle.block'); },
};
const MODE_HINT = {
  get OFF() { return t('quality.firstArticle.offHint'); },
  get WARN() { return t('quality.firstArticle.warnHint'); },
  get BLOCK() { return t('quality.firstArticle.blockHint'); },
};
const STATUS_LABEL = {
  get PENDING() { return t('quality.firstArticle.pending'); },
  get PASSED() { return t('quality.firstArticle.firstArticlePassed'); },
  get FAILED() { return t('quality.firstArticle.firstArticleFailed'); },
  get VOID() { return t('quality.firstArticle.void'); },
};
const MODE_ITEMS = computed(() => (['OFF', 'WARN', 'BLOCK'] as FirstArticleMode[]).map((m) => ({ label: MODE_LABEL[m], value: m })));

async function loadPolicy() {
  policyFailed.value = false;
  try {
    const res = await getPolicy(factoryId.value);
    if (res.success && res.data) { policy.value = res.data; modeDraft.value = res.data.mode; }
    else policyFailed.value = true;
  } catch { policyFailed.value = true; }
}
async function confirmPolicy() {
  try {
    const res = await updatePolicy(factoryId.value, modeDraft.value);
    if (!res.success) { ElMessage.error(res.message || t('quality.first_article_index.message_6309a3bb5ba4')); return; }
    policy.value = res.data;
    policyConfirm.value = false;
    ElMessage.success(t('quality.firstArticle.firstArticleModeChangedTo', { v0: MODE_LABEL[modeDraft.value] }));
  } catch (e) { ElMessage.error(errorText(e, t('quality.firstArticle.saveFailed'))); }
}

// ==================== 页签 ====================
const activeTab = ref<'tasks' | 'inspections' | 'standards'>('tasks');
const TABS = computed<TabsItem[]>(() => [
  { label: t('quality.first_article_index.label_3860d246825f'), value: 'tasks', slot: 'tasks' },
  { label: t('quality.first_article_index.label_ccee82e49032'), value: 'inspections', slot: 'inspections' },
  { label: t('quality.first_article_index.label_0c042d2f6c04'), value: 'standards', slot: 'standards' },
]);

// ==================== 工序首检表 ====================
const openOnly = ref(true);
const taskRows = ref<TaskRow[]>([]);
const taskTotal = ref(0);
const taskPage = ref(1);
const taskLoading = ref(false);
const taskFailed = ref(false);
const taskColumns = computed<TableColumn<TaskRow>[]>(() => [
  { id: 'batch', header: t('quality.firstArticle.batch') },
  { id: 'process', header: t('quality.firstArticle.process') },
  { accessorKey: 'productTypeId', header: t('quality.firstArticle.product') },
  { id: 'taskStatus', header: t('quality.firstArticle.taskStatus') },
  { id: 'started', header: t('quality.firstArticle.startTime') },
  { accessorKey: 'standardName', header: t('quality.firstArticle.firstArticleStandard') },
  { id: 'fa', header: t('quality.firstArticle.firstArticleStatus') },
  { id: 'actions', header: t('quality.firstArticle.actions') },
]);
async function loadTasks() {
  taskLoading.value = true;
  taskFailed.value = false;
  try {
    const res = await listTasks(factoryId.value, { openOnly: openOnly.value, page: taskPage.value, size: 20 });
    if (res.success && res.data) { taskRows.value = res.data.content ?? []; taskTotal.value = res.data.totalElements ?? 0; }
    else { taskFailed.value = true; ElMessage.error(res.message || t('quality.first_article_index.message_892c598f642e')); }
  } catch (e) { taskFailed.value = true; ElMessage.error(errorText(e, t('quality.firstArticle.failedToLoadFirstArticleTasks'))); }
  finally { taskLoading.value = false; }
}
function faColor(row: TaskRow) {
  return TASK_FA_COLOR[row.firstArticleStatus];
}
function inspectionColor(i: InspectionView) {
  return STATUS_COLOR[i.status];
}
function itemNames(s: StandardView) {
  return s.items.map((i) => i.name).join('、');
}
function actionsOf(row: TaskRow) {
  return rowActions(row, { canRequest: canRequest.value, canJudge: canJudge.value });
}

// ==================== 送检 (确认层) ====================
const requestTarget = ref<TaskRow | null>(null);
const requestForm = ref({ quantity: '', unit: '', notes: '' });
const requestSubmitting = ref(false);
function openRequest(row: TaskRow) {
  requestTarget.value = row;
  requestForm.value = { quantity: '', unit: '', notes: '' };
}
async function confirmRequest() {
  if (!requestTarget.value) return;
  const q = requestForm.value.quantity.trim();
  const quantity = q ? Number(q) : null;
  if (quantity !== null && !Number.isFinite(quantity)) { ElMessage.error(t('quality.first_article_index.message_b49ce1d9b3b6')); return; }
  requestSubmitting.value = true;
  try {
    const res = await requestInspection(factoryId.value, {
      taskId: requestTarget.value.taskId, sampleQuantity: quantity,
      sampleUnit: requestForm.value.unit.trim() || null, notes: requestForm.value.notes.trim() || null,
    });
    if (!res.success) { ElMessage.error(res.message || t('quality.first_article_index.message_ad8b0af7691f')); return; }
    ElMessage.success(t('quality.first_article_index.message_a0c652da89a9'));
    requestTarget.value = null;
    await Promise.all([loadTasks(), loadInspections()]);
  } catch (e) { ElMessage.error(errorText(e, t('quality.firstArticle.inspectionRequestFailed'))); }
  finally { requestSubmitting.value = false; }
}

// ==================== 判定 (预览 → 确认) ====================
const judgeTarget = ref<InspectionView | null>(null);
const judgeValues = ref<Record<string, string>>({});
const judgeVerdict = ref<Verdict | null>(null);
const judgeNotes = ref('');
const judgeSelfReason = ref('');
const judgePreviewData = ref<JudgePreview | null>(null);
const judgeBusy = ref(false);
const VERDICT_ITEMS = computed(() => [{ label: t('quality.first_article_index.label_c650fd09f09a'), value: 'PASSED' }, { label: t('quality.first_article_index.label_655a0b0d7e8f'), value: 'FAILED' }]);
async function openJudge(inspectionId: number) {
  try {
    const res = await getInspection(factoryId.value, inspectionId);
    if (!res.success || !res.data) { ElMessage.error(res.message || t('quality.first_article_index.message_b03dd6c13c71')); return; }
    judgeTarget.value = res.data;
    judgeValues.value = {};
    judgeVerdict.value = null;
    judgeNotes.value = '';
    judgeSelfReason.value = '';
    judgePreviewData.value = null;
  } catch (e) { ElMessage.error(errorText(e, t('quality.firstArticle.failedToReadInspection'))); }
}
function judgeBody() {
  const built = buildResults(judgeTarget.value?.standardItems ?? [], judgeValues.value);
  if (built.error) { ElMessage.error(built.error); return null; }
  return {
    results: built.results, verdict: judgeVerdict.value, notes: judgeNotes.value.trim() || null,
    selfJudgeReason: judgeSelfReason.value.trim() || null,
  };
}
async function runJudgePreview() {
  if (!judgeTarget.value) return;
  const body = judgeBody();
  if (!body) return;
  judgeBusy.value = true;
  try {
    const res = await previewJudge(factoryId.value, judgeTarget.value.id, body);
    if (!res.success || !res.data) { judgePreviewData.value = null; ElMessage.error(res.message || t('quality.first_article_index.message_9094e63b8f45')); return; }
    judgePreviewData.value = res.data;
    if (!judgeVerdict.value && res.data.autoVerdict) judgeVerdict.value = res.data.autoVerdict;
  } catch (e) { judgePreviewData.value = null; ElMessage.error(errorText(e, t('quality.firstArticle.previewFailed'))); }
  finally { judgeBusy.value = false; }
}
function onJudgeInputChanged() {
  judgePreviewData.value = null; // 改了输入, 旧预览作废, 必须重新预览才能确认
}
async function confirmJudge() {
  if (!judgeTarget.value) return;
  const body = judgeBody();
  if (!body) return;
  judgeBusy.value = true;
  try {
    const check = await previewJudge(factoryId.value, judgeTarget.value.id, body);
    if (!check.success || !check.data) { ElMessage.error(check.message || t('quality.first_article_index.message_9094e63b8f45')); return; }
    judgePreviewData.value = check.data;
    if (!check.data.canSubmit) { ElMessage.warning(check.data.message); return; }
    const res = await judgeInspection(factoryId.value, judgeTarget.value.id, body);
    if (!res.success) { ElMessage.error(res.message || t('quality.first_article_index.message_932117448417')); return; }
    ElMessage.success(t('quality.firstArticle.verdictRecorded', { v0: res.data ? STATUS_LABEL[res.data.status] : '' }));
    judgeTarget.value = null;
    await Promise.all([loadTasks(), loadInspections()]);
  } catch (e) { ElMessage.error(errorText(e, t('quality.firstArticle.verdictFailed'))); }
  finally { judgeBusy.value = false; }
}

// ==================== 首检单 ====================
const inspectionRows = ref<InspectionView[]>([]);
const inspectionTotal = ref(0);
const inspectionPage = ref(1);
const inspectionStatus = ref<FirstArticleStatus | 'ALL'>('ALL');
const inspectionLoading = ref(false);
const inspectionFailed = ref(false);
const INSPECTION_STATUS_ITEMS = computed(() => [
  { label: t('quality.first_article_index.label_0a379c1e7398'), value: 'ALL' },
  ...(['PENDING', 'PASSED', 'FAILED', 'VOID'] as FirstArticleStatus[]).map((s) => ({ label: STATUS_LABEL[s], value: s })),
]);
const inspectionColumns = computed<TableColumn<InspectionView>[]>(() => [
  { accessorKey: 'id', header: t('quality.firstArticle.recordID') },
  { id: 'process', header: t('quality.firstArticle.process') },
  { accessorKey: 'taskId', header: t('quality.firstArticle.processTask') },
  { id: 'standard', header: t('quality.firstArticle.standard') },
  { id: 'status', header: t('quality.firstArticle.status') },
  { id: 'sample', header: t('quality.firstArticle.sampleQuantity') },
  { id: 'requested', header: t('quality.firstArticle.requestedAt') },
  { id: 'judged', header: t('quality.firstArticle.judgedAt') },
  { id: 'notes', header: t('quality.firstArticle.notes') },
  { id: 'actions', header: t('quality.firstArticle.actions') },
]);
async function loadInspections() {
  inspectionLoading.value = true;
  inspectionFailed.value = false;
  try {
    const res = await listInspections(factoryId.value, {
      status: inspectionStatus.value === 'ALL' ? null : inspectionStatus.value, page: inspectionPage.value, size: 20,
    });
    if (res.success && res.data) { inspectionRows.value = res.data.content ?? []; inspectionTotal.value = res.data.totalElements ?? 0; }
    else { inspectionFailed.value = true; ElMessage.error(res.message || t('quality.first_article_index.message_f5682bfdd0ba')); }
  } catch (e) { inspectionFailed.value = true; ElMessage.error(errorText(e, t('quality.firstArticle.failedToLoadInspections'))); }
  finally { inspectionLoading.value = false; }
}
function inspectionNote(i: InspectionView) {
  if (i.status === 'VOID') return t('quality.firstArticle.voided', { v0: i.voidReason ?? '' });
  const failed = (i.results ?? []).filter((r) => r.pass === false).map((r) => r.name);
  const parts = [failed.length ? t('quality.firstArticle.failedChecks', { v0: failed.join('、') }) : '', i.judgeNotes ?? '', i.requestNotes ?? ''];
  return parts.filter(Boolean).join('；') || '—';
}

// ==================== 作废 (确认层, 写原因) ====================
const voidTarget = ref<InspectionView | null>(null);
const voidReason = ref('');
async function confirmVoid() {
  if (!voidTarget.value) return;
  if (!voidReason.value.trim()) { ElMessage.warning(t('quality.first_article_index.message_ddf7821d1dce')); return; }
  try {
    const res = await voidInspection(factoryId.value, voidTarget.value.id, voidReason.value.trim());
    if (!res.success) { ElMessage.error(res.message || t('quality.first_article_index.message_34e66aee8f29')); return; }
    ElMessage.success(t('quality.first_article_index.message_5fdb7e007851'));
    voidTarget.value = null;
    voidReason.value = '';
    await Promise.all([loadTasks(), loadInspections()]);
  } catch (e) { ElMessage.error(errorText(e, t('quality.firstArticle.couldNotVoidInspection'))); }
}

// ==================== 首检标准 ====================
const standards = ref<StandardView[]>([]);
const includeInactive = ref(false);
const standardsLoading = ref(false);
const standardsFailed = ref(false);
const processes = ref<WorkProcessItem[]>([]);
const standardColumns = computed<TableColumn<StandardView>[]>(() => [
  { accessorKey: 'name', header: t('quality.firstArticle.standard') },
  { id: 'process', header: t('quality.firstArticle.process') },
  { id: 'items', header: t('quality.firstArticle.checks') },
  { id: 'state', header: t('quality.firstArticle.status') },
  { id: 'updated', header: t('quality.firstArticle.updatedAt') },
  { id: 'actions', header: t('quality.firstArticle.actions') },
]);
async function loadStandards() {
  standardsLoading.value = true;
  standardsFailed.value = false;
  try {
    const res = await listStandards(factoryId.value, includeInactive.value);
    if (res.success && res.data) standards.value = res.data;
    else { standardsFailed.value = true; ElMessage.error(res.message || t('quality.first_article_index.message_ed6025acd05a')); }
  } catch (e) { standardsFailed.value = true; ElMessage.error(errorText(e, t('quality.firstArticle.failedToLoadFirstArticleStandards'))); }
  finally { standardsLoading.value = false; }
}
async function loadProcesses() {
  try {
    const res = await getActiveWorkProcesses(factoryId.value);
    if (res.success && res.data) processes.value = res.data;
  } catch { /* 工序下拉读不到时, 保存预览会报「工序不存在」; 不造假选项 */ }
}
const processItems = computed(() => processes.value.map((p) => ({ label: p.processName, value: p.id })));
const TYPE_ITEMS = computed(() => [{ label: t('quality.first_article_index.label_c5500a58e0c5'), value: 'NUMERIC' }, { label: t('quality.first_article_index.label_bb7486f4410f'), value: 'OPTION' }]);

const editOpen = ref(false);
const editId = ref<number | null>(null);
const editProcessId = ref<string | undefined>(undefined);
const editName = ref('');
const editDrafts = ref<ItemDraft[]>([]);
const editPreview = ref<StandardPreview | null>(null);
const editBusy = ref(false);
function openCreate() {
  editId.value = null;
  editProcessId.value = undefined;
  editName.value = '';
  editDrafts.value = [emptyDraft('NUMERIC')];
  editPreview.value = null;
  editOpen.value = true;
}
function openEdit(s: StandardView) {
  editId.value = s.id;
  editProcessId.value = s.workProcessId;
  editName.value = s.name;
  editDrafts.value = s.items.map(itemToDraft);
  editPreview.value = null;
  editOpen.value = true;
}
function standardBody(): StandardRequest | null {
  const { items, error } = draftsToItems(editDrafts.value);
  if (error) { ElMessage.error(error); return null; }
  return { id: editId.value, workProcessId: editProcessId.value ?? null, name: editName.value, items };
}
function onEditChanged() { editPreview.value = null; }
async function runStandardPreview() {
  const body = standardBody();
  if (!body) return;
  editBusy.value = true;
  try {
    const res = await previewStandard(factoryId.value, body);
    if (!res.success || !res.data) { editPreview.value = null; ElMessage.error(res.message || t('quality.first_article_index.message_9094e63b8f45')); return; }
    editPreview.value = res.data;
  } catch (e) { editPreview.value = null; ElMessage.error(errorText(e, t('quality.firstArticle.previewFailed'))); }
  finally { editBusy.value = false; }
}
async function confirmStandard() {
  const body = standardBody();
  if (!body || !editPreview.value) return;
  editBusy.value = true;
  try {
    const res = await saveStandard(factoryId.value, body);
    if (!res.success || !res.data) { ElMessage.error(res.message || t('quality.first_article_index.message_6309a3bb5ba4')); return; }
    ElMessage.success(t('quality.firstArticle.savedRevisionChecks', { v0: res.data.name, v1: res.data.revision, v2: res.data.items.length }));
    editOpen.value = false;
    await Promise.all([loadStandards(), loadTasks()]);
  } catch (e) { ElMessage.error(errorText(e, t('quality.firstArticle.saveFailed'))); }
  finally { editBusy.value = false; }
}

const deactivateTarget = ref<StandardView | null>(null);
const deactivateReason = ref('');
async function confirmDeactivate() {
  if (!deactivateTarget.value) return;
  if (!deactivateReason.value.trim()) { ElMessage.warning(t('quality.first_article_index.message_9f3ba3bdbf74')); return; }
  try {
    const res = await deactivateStandard(factoryId.value, deactivateTarget.value.id, deactivateReason.value.trim());
    if (!res.success) { ElMessage.error(res.message || t('quality.first_article_index.message_f965cd88dade')); return; }
    ElMessage.success(t('quality.first_article_index.message_96cf30a1a03e'));
    deactivateTarget.value = null;
    deactivateReason.value = '';
    await Promise.all([loadStandards(), loadTasks()]);
  } catch (e) { ElMessage.error(errorText(e, t('quality.firstArticle.couldNotDeactivate'))); }
}

onMounted(async () => {
  if (!factoryId.value) return;
  await Promise.all([loadPolicy(), loadTasks(), loadInspections(), loadStandards(), loadProcesses()]);
});
</script>

<template>
  <div class="page" data-testid="first-article-page">
    <section class="cs-card">
      <header class="cs-card-head">
        <h2>{{ t('quality.first_article_index.text_3860d246825f') }}</h2>
        <span class="count">{{ t('quality.first_article_index.text_1bc307da07f1') }}</span>
      </header>
      <div class="policy" data-testid="first-article-policy">
        <span class="label">{{ t('quality.first_article_index.text_606f0d0f40b2') }}</span>
        <template v-if="policyFailed"><span class="error">{{ t('quality.first_article_index.text_fc66aa5d7d06') }}</span></template>
        <template v-else-if="policy">
          <UBadge :color="policy.mode === 'OFF' ? 'neutral' : policy.mode === 'WARN' ? 'warning' : 'error'" variant="soft">{{ MODE_LABEL[policy.mode] }}</UBadge>
          <span class="muted">{{ MODE_HINT[policy.mode] }}<template v-if="!policy.configured">{{ t('quality.first_article_index.text_af8547214d02') }}</template></span>
          <template v-if="canEditPolicy">
            <USelect v-model="modeDraft" :items="MODE_ITEMS" class="w-28" data-testid="first-article-mode" />
            <UButton size="sm" color="neutral" variant="outline" :disabled="modeDraft === policy.mode" @click="policyConfirm = true">{{ t('quality.first_article_index.action_b89e27236d08') }}</UButton>
          </template>
        </template>
      </div>
    </section>

    <UTabs v-model="activeTab" :items="TABS" variant="link" class="mt-3" :ui="{ content: 'pt-3' }">
      <template #tasks>
        <section class="cs-card">
          <div class="filters">
            <UCheckbox v-model="openOnly" :label="t('quality.first_article_index.label_722e5fb1cf07')" @update:model-value="() => { taskPage = 1; loadTasks(); }" />
            <span class="muted">{{ t('quality.first_article_index.text_76e547a8fa54') }} {{ taskTotal }} {{ t('quality.first_article_index.text_66779838d9e6') }}</span>
          </div>
          <UAlert v-if="taskFailed" color="error" variant="subtle" :title="t('quality.first_article_index.title_451e09b4a700')" class="mx-5 mb-3" />
          <UTable :data="taskRows" :columns="taskColumns" :loading="taskLoading" class="cs-table" data-testid="first-article-tasks">
            <template #empty>{{ t('quality.first_article_index.text_dd4a0040c7ae') }}</template>
            <template #batch-cell="{ row }">{{ row.original.batchNumber ?? t('quality.firstArticle.batch_36', { v0: row.original.productionBatchId }) }}</template>
            <template #process-cell="{ row }">{{ row.original.processName ?? row.original.workProcessId }}</template>
            <template #taskStatus-cell="{ row }">{{ row.original.taskStatusLabel }}</template>
            <template #started-cell="{ row }">{{ time(row.original.actualStartAt) }}</template>
            <template #fa-cell="{ row }">
              <UBadge :color="faColor(row.original)" variant="soft">{{ row.original.firstArticleStatusLabel }}</UBadge>
            </template>
            <template #actions-cell="{ row }">
              <div class="ops">
                <UButton v-if="actionsOf(row.original).request" size="xs" data-testid="fa-request" @click="openRequest(row.original)">{{ t('quality.first_article_index.action_cec53e33d6e4') }}</UButton>
                <UButton v-if="actionsOf(row.original).judge" size="xs" color="primary" variant="soft" data-testid="fa-judge" @click="openJudge(row.original.latestInspectionId!)">{{ t('quality.first_article_index.action_15c58df57646') }}</UButton>
                <UButton v-if="row.original.latestInspectionId && !actionsOf(row.original).judge" size="xs" color="neutral" variant="link" @click="openJudge(row.original.latestInspectionId!)">{{ t('quality.first_article_index.action_db8db0530432') }}</UButton>
              </div>
            </template>
          </UTable>
          <div class="pager">
            <UPagination v-model:page="taskPage" :items-per-page="20" :total="taskTotal" show-edges :sibling-count="1" @update:page="loadTasks" />
          </div>
        </section>
      </template>

      <template #inspections>
        <section class="cs-card">
          <div class="filters">
            <USelect v-model="inspectionStatus" :items="INSPECTION_STATUS_ITEMS" class="w-36" @update:model-value="() => { inspectionPage = 1; loadInspections(); }" />
            <span class="muted">{{ t('quality.first_article_index.text_76e547a8fa54') }} {{ inspectionTotal }} {{ t('quality.first_article_index.text_f56a049fcc23') }}</span>
          </div>
          <UAlert v-if="inspectionFailed" color="error" variant="subtle" :title="t('quality.first_article_index.title_3392c4be13c1')" class="mx-5 mb-3" />
          <UTable :data="inspectionRows" :columns="inspectionColumns" :loading="inspectionLoading" class="cs-table" data-testid="first-article-inspections">
            <template #empty>{{ t('quality.first_article_index.text_66b54873015e') }}</template>
            <template #process-cell="{ row }">{{ row.original.processName ?? row.original.workProcessId }}</template>
            <template #standard-cell="{ row }">{{ row.original.standardName }} {{ t('quality.first_article_index.text_ca0b53cf6fe3') }} {{ row.original.standardRevision }} {{ t('quality.first_article_index.text_39d567f3aea5') }}</template>
            <template #status-cell="{ row }"><UBadge :color="inspectionColor(row.original)" variant="soft">{{ row.original.statusLabel }}</UBadge></template>
            <template #sample-cell="{ row }">{{ row.original.sampleQuantity != null ? `${row.original.sampleQuantity} ${row.original.sampleUnit ?? ''}` : '—' }}</template>
            <template #requested-cell="{ row }">{{ time(row.original.requestedAt) }}</template>
            <template #judged-cell="{ row }">{{ time(row.original.judgedAt) }}</template>
            <template #notes-cell="{ row }"><span class="note">{{ inspectionNote(row.original) }}</span></template>
            <template #actions-cell="{ row }">
              <div class="ops">
                <UButton v-if="row.original.status === 'PENDING' && canJudge" size="xs" color="primary" variant="soft" @click="openJudge(row.original.id)">{{ t('quality.first_article_index.action_15c58df57646') }}</UButton>
                <UButton v-else size="xs" color="neutral" variant="link" @click="openJudge(row.original.id)">{{ t('quality.first_article_index.action_db8db0530432') }}</UButton>
                <UButton v-if="row.original.status !== 'VOID' && canJudge" size="xs" color="error" variant="link" @click="voidTarget = row.original; voidReason = ''">{{ t('quality.first_article_index.action_d1a61d663759') }}</UButton>
              </div>
            </template>
          </UTable>
          <div class="pager">
            <UPagination v-model:page="inspectionPage" :items-per-page="20" :total="inspectionTotal" show-edges :sibling-count="1" @update:page="loadInspections" />
          </div>
        </section>
      </template>

      <template #standards>
        <section class="cs-card">
          <div class="filters">
            <UButton v-if="canJudge" icon="i-lucide-plus" data-testid="fa-standard-new" @click="openCreate">{{ t('quality.first_article_index.action_a71c32fd259b') }}</UButton>
            <UCheckbox v-model="includeInactive" :label="t('quality.first_article_index.label_5f393914b02b')" @update:model-value="loadStandards" />
          </div>
          <UAlert v-if="standardsFailed" color="error" variant="subtle" :title="t('quality.first_article_index.title_b8d8d4989763')" class="mx-5 mb-3" />
          <UTable :data="standards" :columns="standardColumns" :loading="standardsLoading" class="cs-table" data-testid="first-article-standards">
            <template #empty>{{ t('quality.first_article_index.text_4c9ca740370f') }}</template>
            <template #process-cell="{ row }">{{ row.original.processName ?? row.original.workProcessId }}</template>
            <template #items-cell="{ row }"><span class="note">{{ itemNames(row.original) }}</span></template>
            <template #state-cell="{ row }">
              <UBadge v-if="row.original.active" color="success" variant="soft">{{ t('quality.first_article_index.text_2b697f80230d') }} {{ row.original.revision }} {{ t('quality.first_article_index.text_39d567f3aea5') }}</UBadge>
              <span v-else class="muted">{{ t('quality.first_article_index.text_e51fd1196305') }}{{ row.original.deactivatedReason }}</span>
            </template>
            <template #updated-cell="{ row }">{{ time(row.original.updatedAt) }}</template>
            <template #actions-cell="{ row }">
              <div v-if="row.original.active && canJudge" class="ops">
                <UButton size="xs" color="neutral" variant="link" @click="openEdit(row.original)">{{ t('quality.first_article_index.action_37090f456516') }}</UButton>
                <UButton size="xs" color="error" variant="link" @click="deactivateTarget = row.original; deactivateReason = ''">{{ t('quality.first_article_index.action_4e6fd0e28c55') }}</UButton>
              </div>
            </template>
          </UTable>
        </section>
      </template>
    </UTabs>

    <!-- 改开关: 确认层 -->
    <UModal v-model:open="policyConfirm" :title="t('quality.first_article_index.title_e9f85341a4db')" :description="t('quality.first_article_index.description_ebfaeb434a26')" :ui="{ footer: 'justify-end', description: 'sr-only' }">
      <template #body>
        <p data-testid="fa-policy-confirm">{{ t('quality.first_article_index.text_9cac78290c7c') }}{{ policy ? MODE_LABEL[policy.mode] : '' }}{{ t('quality.first_article_index.text_5301f8059815') }}{{ MODE_LABEL[modeDraft] }}」：{{ MODE_HINT[modeDraft] }}</p>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="policyConfirm = false">{{ t('quality.first_article_index.action_2cd0f3be8738') }}</UButton>
        <UButton @click="confirmPolicy">{{ t('quality.first_article_index.action_4c62c9c5a536') }}</UButton>
      </template>
    </UModal>

    <!-- 送检: 确认层 -->
    <UModal :open="!!requestTarget" :title="t('quality.first_article_index.title_b93377ba40e1')" :description="t('quality.first_article_index.description_c8e5edf26e11')" :ui="{ footer: 'justify-end', description: 'sr-only' }" @update:open="(v: boolean) => { if (!v) requestTarget = null; }">
      <template #body>
        <div v-if="requestTarget" class="form">
          <p>{{ requestTarget.batchNumber ?? t('quality.firstArticle.batch_36', { v0: requestTarget.productionBatchId }) }} · {{ requestTarget.processName }}{{ t('quality.first_article_index.text_2f552c7e4412') }}{{ requestTarget.standardName }}{{ t('quality.first_article_index.text_20a8d5da9d08') }}</p>
          <div class="row2">
            <UFormField :label="t('quality.first_article_index.label_8d726c77d651')"><UInput v-model="requestForm.quantity" :placeholder="t('quality.first_article_index.placeholder_81157070d9a2')" class="w-full" /></UFormField>
            <UFormField :label="t('quality.first_article_index.label_80b19d68b149')"><UInput v-model="requestForm.unit" :placeholder="t('quality.first_article_index.placeholder_56d1484cd0c8')" class="w-full" /></UFormField>
          </div>
          <UFormField :label="t('quality.first_article_index.label_4262c45dc797')"><UTextarea v-model="requestForm.notes" :rows="2" :maxlength="500" :placeholder="t('quality.first_article_index.placeholder_307373513d03')" class="w-full" /></UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="requestTarget = null">{{ t('quality.first_article_index.action_2cd0f3be8738') }}</UButton>
        <UButton :loading="requestSubmitting" data-testid="fa-request-confirm" @click="confirmRequest">{{ t('quality.first_article_index.action_b127a0b6dc09') }}</UButton>
      </template>
    </UModal>

    <!-- 判定: 填实测值 → 服务端预览 → 确认 -->
    <UModal :open="!!judgeTarget" :title="judgeTarget ? t('quality.firstArticle.inspection', { v0: judgeTarget.id, v1: judgeTarget.processName ?? '' }) : t('quality.first_article_index.title_ccee82e49032')" :description="t('quality.first_article_index.description_a54a1b04b47c')" :dismissible="false" :ui="{ footer: 'justify-end', content: 'max-w-[760px]', description: 'sr-only' }" @update:open="(v: boolean) => { if (!v) judgeTarget = null; }">
      <template #body>
        <div v-if="judgeTarget" class="form" data-testid="fa-judge-dialog">
          <p class="muted">{{ t('quality.first_article_index.text_2db2e2f29f91') }}{{ judgeTarget.standardName }}{{ t('quality.first_article_index.text_64a154d101d3') }} {{ judgeTarget.standardRevision }} {{ t('quality.first_article_index.text_327220b5aec9') }} {{ judgeTarget.statusLabel }}<template v-if="judgeTarget.sampleQuantity != null"> {{ t('quality.first_article_index.text_b28a204c6391') }} {{ judgeTarget.sampleQuantity }} {{ judgeTarget.sampleUnit }}</template></p>
          <template v-if="judgeTarget.status === 'PENDING' && canJudge">
            <div v-for="it in judgeTarget.standardItems" :key="it.key ?? it.name" class="item-line">
              <span class="item-name">{{ it.name }}<span v-if="it.required !== false" class="req">*</span></span>
              <span class="muted rule">{{ it.type === 'NUMERIC' ? `${it.lower ?? ''} ~ ${it.upper ?? ''} ${it.unit ?? ''}` : t('quality.firstArticle.pass', { v0: (it.passOptions ?? []).join(' / ') }) }}</span>
              <UInput v-if="it.type === 'NUMERIC'" v-model="judgeValues[it.key ?? '']" :placeholder="t('quality.first_article_index.placeholder_f82856d03d1c')" class="w-36" @update:model-value="onJudgeInputChanged" />
              <USelect v-else v-model="judgeValues[it.key ?? '']" :items="(it.options ?? []).map((o) => ({ label: o, value: o }))" :placeholder="t('quality.first_article_index.placeholder_c11330b85234')" class="w-36" @update:model-value="onJudgeInputChanged" />
              <span v-if="judgePreviewData" class="pass" :class="{ bad: judgePreviewData.results.find((r) => r.key === it.key)?.pass === false }">
                {{ (() => { const r = judgePreviewData.results.find((x) => x.key === it.key); return r == null || r.pass == null ? t('quality.firstArticle.missing') : r.pass ? t('quality.firstArticle.pass_40') : t('quality.firstArticle.fail'); })() }}
              </span>
            </div>
            <UFormField :label="t('quality.first_article_index.label_906bda48c91b')"><URadioGroup v-model="judgeVerdict" orientation="horizontal" :items="VERDICT_ITEMS" @update:model-value="onJudgeInputChanged" /></UFormField>
            <UFormField :label="t('quality.first_article_index.label_4262c45dc797')"><UTextarea v-model="judgeNotes" :rows="2" :maxlength="500" :placeholder="t('quality.first_article_index.placeholder_f74228032d9d')" class="w-full" @update:model-value="onJudgeInputChanged" /></UFormField>
            <UFormField v-if="judgePreviewData?.selfJudge" :label="t('quality.first_article_index.label_60200031c7d0')" :help="t('quality.firstArticle.youRequestedThisInspectionIfSelf')">
              <UTextarea v-model="judgeSelfReason" :rows="2" :maxlength="500" :placeholder="t('quality.first_article_index.placeholder_f71c16280aa3')" class="w-full" data-testid="fa-self-reason" @update:model-value="onJudgeInputChanged" />
            </UFormField>
            <UAlert v-if="judgePreviewData" :color="judgePreviewData.canSubmit ? 'info' : 'warning'" variant="subtle" :title="t('quality.firstArticle.auto', { status: judgePreviewData.autoVerdict === 'PASSED' ? t('quality.firstArticle.firstArticlePassed') : t('quality.firstArticle.firstArticleFailed') })" :description="judgePreviewData.message" data-testid="fa-judge-preview" />
          </template>
          <template v-else>
            <div v-for="r in judgeTarget.results ?? []" :key="r.key" class="item-line">
              <span class="item-name">{{ r.name }}</span>
              <span class="muted rule">{{ r.rule }}</span>
              <span>{{ r.numericValue ?? r.optionValue ?? t('quality.first_article_index.text_64747fab2c8f') }}</span>
              <span class="pass" :class="{ bad: r.pass === false }">{{ r.pass == null ? t('quality.first_article_index.text_64747fab2c8f') : r.pass ? t('quality.first_article_index.text_c84ad61b176d') : t('quality.first_article_index.text_08f69e042710') }}</span>
            </div>
            <p v-if="!judgeTarget.results" class="muted">{{ judgeTarget.status === 'PENDING' ? t('quality.first_article_index.text_9e481d75bf0c') : t('quality.first_article_index.text_b6105b83568b') }}</p>
            <p v-if="judgeTarget.judgeNotes">{{ t('quality.first_article_index.text_04a5103755f5') }}{{ judgeTarget.judgeNotes }}</p>
            <p v-if="judgeTarget.selfJudged">{{ t('quality.first_article_index.text_5a358ca0dc78') }}{{ judgeTarget.selfJudgeReason }}</p>
            <p v-if="judgeTarget.voidReason">{{ t('quality.first_article_index.text_00920441d433') }}{{ judgeTarget.voidReason }}</p>
          </template>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="judgeTarget = null">{{ t('quality.first_article_index.action_3fd47edce45b') }}</UButton>
        <template v-if="judgeTarget?.status === 'PENDING' && canJudge">
          <UButton color="neutral" variant="soft" :loading="judgeBusy" data-testid="fa-judge-preview-btn" @click="runJudgePreview">{{ t('quality.first_article_index.action_7ee89a3bcd08') }}</UButton>
          <UButton :disabled="!judgePreviewData || !judgePreviewData.canSubmit" :loading="judgeBusy" data-testid="fa-judge-confirm" @click="confirmJudge">{{ t('quality.first_article_index.action_cab7470b96b8') }}</UButton>
        </template>
      </template>
    </UModal>

    <!-- 作废: 确认层 -->
    <UModal :open="!!voidTarget" :title="t('quality.first_article_index.title_ce8152341c53')" :description="t('quality.first_article_index.description_dd3f2a068320')" :ui="{ footer: 'justify-end', description: 'sr-only' }" @update:open="(v: boolean) => { if (!v) voidTarget = null; }">
      <template #body>
        <div v-if="voidTarget" class="form">
          <p>{{ t('quality.first_article_index.text_ce8152341c53') }} {{ voidTarget.id }}（{{ voidTarget.statusLabel }}{{ t('quality.first_article_index.text_2f292a564ff2') }}</p>
          <UFormField :label="t('quality.first_article_index.label_483695132e49')" required><UTextarea v-model="voidReason" :rows="2" :maxlength="500" class="w-full" /></UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="voidTarget = null">{{ t('quality.first_article_index.action_2cd0f3be8738') }}</UButton>
        <UButton color="error" @click="confirmVoid">{{ t('quality.first_article_index.action_663d9eca3ea4') }}</UButton>
      </template>
    </UModal>

    <!-- 停用标准: 确认层 -->
    <UModal :open="!!deactivateTarget" :title="t('quality.first_article_index.title_9cbce3fec7dc')" :description="t('quality.first_article_index.description_39a1a58a0913')" :ui="{ footer: 'justify-end', description: 'sr-only' }" @update:open="(v: boolean) => { if (!v) deactivateTarget = null; }">
      <template #body>
        <div v-if="deactivateTarget" class="form">
          <p>{{ t('quality.first_article_index.text_c9f890fd0dd2') }}{{ deactivateTarget.name }}{{ t('quality.first_article_index.text_3c5473b99522') }}{{ deactivateTarget.processName }}{{ t('quality.first_article_index.text_b72c16c9cde5') }}</p>
          <UFormField :label="t('quality.first_article_index.label_8e7742046dd6')" required><UTextarea v-model="deactivateReason" :rows="2" :maxlength="500" class="w-full" /></UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="deactivateTarget = null">{{ t('quality.first_article_index.action_2cd0f3be8738') }}</UButton>
        <UButton color="error" @click="confirmDeactivate">{{ t('quality.first_article_index.action_b6c82c2d564b') }}</UButton>
      </template>
    </UModal>

    <!-- 新建 / 修改标准: 编辑 → 服务端预览 → 确认保存 -->
    <UModal v-model:open="editOpen" :title="editId ? t('quality.first_article_index.title_bf17a9af1386') : t('quality.first_article_index.title_a71c32fd259b')" :description="t('quality.first_article_index.description_b8af521f4c81')" :dismissible="false" :ui="{ footer: 'justify-end', content: 'max-w-[900px]', description: 'sr-only' }">
      <template #body>
        <div class="form" data-testid="fa-standard-dialog">
          <div class="row2">
            <UFormField :label="t('quality.first_article_index.label_648cd106a0b7')" required>
              <USelectMenu v-model="editProcessId" value-key="value" :items="processItems" :disabled="!!editId" :placeholder="t('quality.first_article_index.placeholder_d0d23295029c')" class="w-full" @update:model-value="onEditChanged" />
            </UFormField>
            <UFormField :label="t('quality.first_article_index.label_fd9e040d27e1')" required><UInput v-model="editName" :placeholder="t('quality.first_article_index.placeholder_acdf13d77233')" class="w-full" @update:model-value="onEditChanged" /></UFormField>
          </div>
          <div v-for="(d, idx) in editDrafts" :key="idx" class="draft">
            <USelect v-model="d.type" :items="TYPE_ITEMS" class="w-24" @update:model-value="onEditChanged" />
            <UInput v-model="d.name" :placeholder="t('quality.first_article_index.placeholder_f8b2effdaf8f')" class="w-36" @update:model-value="onEditChanged" />
            <template v-if="d.type === 'NUMERIC'">
              <UInput v-model="d.lower" :placeholder="t('quality.first_article_index.placeholder_2c3f8d6ce49a')" class="w-20" @update:model-value="onEditChanged" />
              <UInput v-model="d.upper" :placeholder="t('quality.first_article_index.placeholder_8e7ddbeee310')" class="w-20" @update:model-value="onEditChanged" />
              <UInput v-model="d.target" :placeholder="t('quality.first_article_index.placeholder_73fc8e224248')" class="w-20" @update:model-value="onEditChanged" />
              <UInput v-model="d.unit" :placeholder="t('quality.first_article_index.placeholder_80b19d68b149')" class="w-16" @update:model-value="onEditChanged" />
            </template>
            <template v-else>
              <UInput v-model="d.options" :placeholder="t('quality.first_article_index.placeholder_d9ded4a04bfe')" class="w-48" @update:model-value="onEditChanged" />
              <UInput v-model="d.passOptions" :placeholder="t('quality.first_article_index.placeholder_b900fab9a75f')" class="w-36" @update:model-value="onEditChanged" />
            </template>
            <UCheckbox v-model="d.required" :label="t('quality.first_article_index.label_bd1d601bcb6f')" @update:model-value="onEditChanged" />
            <UButton size="xs" color="neutral" variant="link" icon="i-lucide-x" :aria-label="t('quality.first_article_index.aria_label_730bafe82558')" :disabled="editDrafts.length <= 1" @click="editDrafts.splice(idx, 1); onEditChanged()" />
          </div>
          <div class="ops">
            <UButton size="xs" color="neutral" variant="outline" icon="i-lucide-plus" @click="editDrafts.push(emptyDraft('NUMERIC')); onEditChanged()">{{ t('quality.first_article_index.action_a9d3ebb15948') }}</UButton>
            <UButton size="xs" color="neutral" variant="outline" icon="i-lucide-plus" @click="editDrafts.push(emptyDraft('OPTION')); onEditChanged()">{{ t('quality.first_article_index.action_be60c8d8bf21') }}</UButton>
          </div>
          <UAlert v-if="editPreview" color="info" variant="subtle" data-testid="fa-standard-preview"
            :title="`${editPreview.action === 'CREATE' ? t('quality.firstArticle.create') : t('quality.firstArticle.revise', { version: editPreview.nextRevision })}：${editPreview.processName} · ${editPreview.name}`"
            :description="editPreview.items.map((it, i) => `${it.name}（${editPreview!.ruleTexts[i]}${it.required === false ? t('quality.firstArticle.optional') : ''}）`).join('；')" />
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="editOpen = false">{{ t('quality.first_article_index.action_2cd0f3be8738') }}</UButton>
        <UButton color="neutral" variant="soft" :loading="editBusy" data-testid="fa-standard-preview-btn" @click="runStandardPreview">{{ t('quality.first_article_index.action_13d61fea9f17') }}</UButton>
        <UButton :disabled="!editPreview" :loading="editBusy" data-testid="fa-standard-confirm" @click="confirmStandard">{{ t('quality.first_article_index.action_4a1edb18155e') }}</UButton>
      </template>
    </UModal>
  </div>
</template>

<style scoped>
.page { padding: var(--cs-space-4); }
.cs-card { background: var(--cs-surface); border: 1px solid var(--cs-border); border-radius: var(--cs-radius); min-width: 0; }
.cs-card-head { display: flex; align-items: baseline; gap: var(--cs-space-3); padding: var(--cs-space-4) var(--cs-space-5); border-bottom: 1px solid var(--cs-border); }
.cs-card-head h2 { margin: 0; font-size: var(--cs-type-title); font-weight: 650; color: var(--cs-text); }
.count, .muted { color: var(--cs-muted); font-size: var(--cs-font-small); }
.policy { display: flex; gap: var(--cs-space-3); align-items: center; flex-wrap: wrap; padding: var(--cs-space-3) var(--cs-space-5); }
.policy .label { font-weight: 600; color: var(--cs-text); }
.error { color: var(--cs-danger); }
.filters { display: flex; gap: var(--cs-space-3); align-items: center; flex-wrap: wrap; padding: var(--cs-space-4) var(--cs-space-5); }
.pager { display: flex; justify-content: flex-end; padding: var(--cs-space-4) var(--cs-space-5); }
.ops { display: flex; gap: var(--cs-space-2); align-items: center; flex-wrap: wrap; }
.note { white-space: normal; }
.form { display: flex; flex-direction: column; gap: var(--cs-space-3); }
.row2 { display: grid; grid-template-columns: 1fr 1fr; gap: var(--cs-space-3); }
.draft { display: flex; gap: var(--cs-space-2); align-items: center; flex-wrap: wrap; }
.item-line { display: grid; grid-template-columns: 120px 1fr 160px 60px; gap: var(--cs-space-2); align-items: center; }
.item-name { color: var(--cs-text); }
.req { color: var(--cs-danger); margin-left: 2px; }
.rule { font-variant-numeric: tabular-nums; }
.pass { color: var(--cs-success); font-weight: 600; }
.pass.bad { color: var(--cs-danger); }
:deep(.cs-table th) { height: 32px; padding-block: 4px; font-size: var(--cs-font-small); font-weight: 500; color: var(--cs-muted); background: var(--cs-surface-subtle); white-space: nowrap; }
:deep(.cs-table td) { font-size: 13px; padding-block: 0; height: var(--cs-row-height); color: var(--cs-text); border-color: var(--cs-border); }
</style>
