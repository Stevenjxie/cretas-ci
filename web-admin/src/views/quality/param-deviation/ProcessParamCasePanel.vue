<script setup lang="ts">
import { CompatAlert, CompatButton, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatInput, CompatOption, CompatRadioButton, CompatRadioGroup, CompatSelect, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { computed, onMounted, ref, watch } from 'vue';

import { Refresh } from '@element-plus/icons-vue';
import { ApiError } from '@/types/api';
import {
  assignProcessParamCase,
  getProcessParamCase,
  listProcessParamCaseAssignees,
  listProcessParamCases,
  resolveProcessParamCase,
  startProcessParamCaseVerify,
  type ProcessParamCaseAssignee,
  type ProcessParamCaseDetail,
  type ProcessParamCaseResolution,
  type ProcessParamCaseView,
} from '@/api/processParamDeviationCase';

const props = defineProps<{
  factoryId: string;
  canWrite: boolean;
}>();

const rows = ref<ProcessParamCaseView[]>([]);
const loading = ref(false);
const loadError = ref('');
const detail = ref<ProcessParamCaseDetail | null>(null);
const detailLoading = ref(false);
const detailError = ref('');
const assignees = ref<ProcessParamCaseAssignee[]>([]);
const assigneesLoading = ref(false);
const assigneesError = ref('');
const selectedOwnerId = ref<number | null>(null);
const resolution = ref<ProcessParamCaseResolution | ''>('');
const resolutionNote = ref('');
const actionLoading = ref(false);
const actionError = ref('');
const caseFilter = ref<'open' | 'all'>('open');
const casePage = ref(0);
const detailTarget = ref<ProcessParamCaseView | null>(null);
let loadSequence = 0;
let detailSequence = 0;

const CASE_PAGE_SIZE = 50;

const resolutionOptions: Array<{ value: ProcessParamCaseResolution; label: string }> = [
  { value: 'REASONABLE', label: t('quality.param_deviation_processparamcasepanel.label_604de3ffed97') },
  { value: 'CORRECTED', label: t('quality.param_deviation_processparamcasepanel.label_bd022815041c') },
  { value: 'STANDARD_UPDATE', label: t('quality.param_deviation_processparamcasepanel.label_929225ec9f7a') },
  { value: 'DATA_ERROR', label: t('quality.param_deviation_processparamcasepanel.label_4e64431b203a') },
];

const isClosed = computed(() => detail.value?.caseView.stage === 'CLOSED');
const canAssign = computed(() => props.canWrite && !!detail.value && !isClosed.value);
const canStart = computed(() => canAssign.value
  && detail.value?.caseView.stage === 'DETECTED'
  && detail.value.caseView.ownerUserId != null);
const canResolve = computed(() => canAssign.value && detail.value?.caseView.stage === 'EXECUTING');

function errorText(error: unknown, fallback: string): string {
  if (error instanceof ApiError) return error.message || fallback;
  if (error instanceof Error) return error.message || fallback;
  return fallback;
}

function conflictText(error: unknown): string {
  const message = errorText(error, '服务器拒绝了这次操作');
  return error instanceof ApiError && error.status === 409
    ? `${message} 请刷新后重新确认，已填写的说明仍保留。`
    : message;
}

function stageLabel(row: ProcessParamCaseView): string {
  return row.stageLabel || ({ DETECTED: '待处理', EXECUTING: '核查中', CLOSED: '已关闭' }[row.stage] ?? row.stage);
}

function statusLabel(status: string): string {
  return status === 'HIGH' ? '偏高' : status === 'LOW' ? '偏低' : status === 'OK' ? '已恢复正常' : '状态待确认';
}

function valueText(value: number | null, unit: string | null): string {
  return value == null ? '—' : `${value}${unit ? ` ${unit}` : ''}`;
}

const emptyDescription = computed(() => {
  if (casePage.value > 0) return `第 ${casePage.value + 1} 页没有记录，可返回上一页或继续查询下一页`;
  return caseFilter.value === 'open' ? '当前没有待处理的普通工艺参数异常' : '当前没有普通工艺参数异常历史';
});

async function loadCases(page = casePage.value): Promise<void> {
  const factoryId = props.factoryId;
  casePage.value = page;
  const sequence = ++loadSequence;
  rows.value = [];
  loadError.value = '';
  if (!factoryId) return;
  loading.value = true;
  try {
    // Keep closed rows visible as read-only history; the backend defaults to
    // openOnly=true, so the panel opts into the full source-specific list.
    const response = await listProcessParamCases(factoryId, {
      openOnly: caseFilter.value === 'open',
      page,
      size: CASE_PAGE_SIZE,
    });
    if (sequence !== loadSequence) return;
    if (!response.success || !Array.isArray(response.data)) {
      throw new Error(response.message || '工艺参数异常列表读取失败');
    }
    rows.value = response.data;
  } catch (error) {
    if (sequence !== loadSequence) return;
    loadError.value = errorText(error, '工艺参数异常列表读取失败，请重试');
  } finally {
    if (sequence === loadSequence) loading.value = false;
  }
}

function changeCaseFilter(): void {
  detail.value = null;
  detailTarget.value = null;
  detailError.value = '';
  casePage.value = 0;
  void loadCases(0);
}

function previousCasePage(): void {
  if (casePage.value > 0) void loadCases(casePage.value - 1);
}

function nextCasePage(): void {
  // A short or empty page is not evidence that this is the last visible page:
  // the backend reads a database page before applying source-visibility rules.
  // Let the user probe the next page explicitly.
  if (!loading.value) void loadCases(casePage.value + 1);
}

async function loadAssignees(): Promise<void> {
  if (!props.canWrite || !props.factoryId || assignees.value.length > 0 || assigneesLoading.value) return;
  assigneesLoading.value = true;
  assigneesError.value = '';
  try {
    const response = await listProcessParamCaseAssignees(props.factoryId);
    if (!response.success || !Array.isArray(response.data)) {
      throw new Error(response.message || '负责人名录读取失败');
    }
    assignees.value = response.data;
  } catch (error) {
    assigneesError.value = errorText(error, '负责人名录读取失败，请重试');
  } finally {
    assigneesLoading.value = false;
  }
}

async function loadDetail(row: ProcessParamCaseView, preserveDraft = false): Promise<void> {
  const factoryId = props.factoryId;
  const sequence = ++detailSequence;
  const draftResolution = resolution.value;
  const draftNote = resolutionNote.value;
  detailTarget.value = row;
  if (!preserveDraft) detail.value = null;
  detailError.value = '';
  actionError.value = '';
  selectedOwnerId.value = row.ownerUserId;
  if (!preserveDraft) {
    resolution.value = '';
    resolutionNote.value = '';
  }
  detailLoading.value = true;
  try {
    const response = await getProcessParamCase(factoryId, row.id);
    if (sequence !== detailSequence || factoryId !== props.factoryId) return;
    if (!response.success || !response.data) throw new Error(response.message || '异常详情读取失败');
    detail.value = response.data;
    selectedOwnerId.value = response.data.caseView.ownerUserId;
    if (preserveDraft) {
      resolution.value = draftResolution;
      resolutionNote.value = draftNote;
    } else {
      resolutionNote.value = response.data.resolutionNote || '';
    }
    if (response.data.caseView.stage !== 'CLOSED') await loadAssignees();
  } catch (error) {
    if (sequence !== detailSequence || factoryId !== props.factoryId) return;
    detailError.value = errorText(error, '异常详情读取失败，请重试');
  } finally {
    if (sequence === detailSequence) detailLoading.value = false;
  }
}

function openDetail(row: ProcessParamCaseView): void {
  void loadDetail(row);
}

function refreshDetail(): void {
  if (detailTarget.value) void loadDetail(detailTarget.value, true);
}

async function refreshAfterAction(factoryId: string, caseId: string): Promise<void> {
  if (factoryId !== props.factoryId || detail.value?.caseView.id !== caseId || !detailTarget.value) return;
  await loadDetail({ ...detailTarget.value, id: caseId });
  await loadCases();
}

async function assign(): Promise<void> {
  const current = detail.value;
  const factoryId = props.factoryId;
  const caseId = current?.caseView.id;
  const version = current?.caseView.version;
  if (!canAssign.value || !current || !caseId || version == null || selectedOwnerId.value == null) return;
  const ownerUserId = selectedOwnerId.value;
  actionLoading.value = true;
  actionError.value = '';
  try {
    const response = await assignProcessParamCase(factoryId, caseId, {
      ownerUserId,
      version,
    });
    if (!response.success) throw new Error(response.message || '指定负责人失败');
    ElMessage.success(t('quality.param_deviation_processparamcasepanel.message_fd755e9dde97'));
    await refreshAfterAction(factoryId, caseId);
  } catch (error) {
    actionError.value = conflictText(error);
  } finally {
    actionLoading.value = false;
  }
}

async function startVerify(): Promise<void> {
  const current = detail.value;
  const factoryId = props.factoryId;
  const caseId = current?.caseView.id;
  const version = current?.caseView.version;
  if (!canStart.value || !current || !caseId || version == null) return;
  actionLoading.value = true;
  actionError.value = '';
  try {
    const response = await startProcessParamCaseVerify(factoryId, caseId, { version });
    if (!response.success) throw new Error(response.message || '开始核查失败');
    ElMessage.success(t('quality.param_deviation_processparamcasepanel.message_b85e0510ba5e'));
    await refreshAfterAction(factoryId, caseId);
  } catch (error) {
    actionError.value = conflictText(error);
  } finally {
    actionLoading.value = false;
  }
}

async function resolveCase(): Promise<void> {
  const current = detail.value;
  const factoryId = props.factoryId;
  const caseId = current?.caseView.id;
  const version = current?.caseView.version;
  const selectedResolution = resolution.value;
  const note = resolutionNote.value.trim();
  if (!canResolve.value || !current || !caseId || version == null || !selectedResolution || !note) return;
  actionLoading.value = true;
  actionError.value = '';
  try {
    const response = await resolveProcessParamCase(factoryId, caseId, {
      resolution: selectedResolution,
      note,
      version,
    });
    if (!response.success) throw new Error(response.message || '提交处理结果失败');
    ElMessage.success(t('quality.param_deviation_processparamcasepanel.message_42077382ee8e'));
    await refreshAfterAction(factoryId, caseId);
  } catch (error) {
    // Keep the note and selected resolution after a 409 so the user can refresh
    // deliberately and re-confirm instead of losing an audit-relevant explanation.
    actionError.value = conflictText(error);
  } finally {
    actionLoading.value = false;
  }
}

watch(() => props.factoryId, () => {
  detail.value = null;
  detailTarget.value = null;
  assignees.value = [];
  casePage.value = 0;
  void loadCases(0);
});

onMounted(() => { void loadCases(); });
</script>

<template>
  <section class="case-panel" data-testid="process-param-case-panel">
    <div class="panel-header">
      <div>
        <h3>{{ t('quality.param_deviation_processparamcasepanel.text_003d5b36d213') }}</h3>
        <p>{{ t('quality.param_deviation_processparamcasepanel.text_e087b1a31a1b') }}</p>
      </div>
      <CompatButton :icon="Refresh" :loading="loading" data-testid="param-case-refresh" @click="loadCases">{{ t('quality.param_deviation_processparamcasepanel.action_aee887434131') }}</CompatButton>
    </div>

    <div class="case-filter-row">
      <span class="filter-label">{{ t('quality.param_deviation_processparamcasepanel.text_ddba9bd90615') }}</span>
      <CompatRadioGroup v-model="caseFilter" size="small" data-testid="param-case-filter" @change="changeCaseFilter">
        <CompatRadioButton label="open">{{ t('quality.param_deviation_processparamcasepanel.text_999a459c3f3f') }}</CompatRadioButton>
        <CompatRadioButton label="all">{{ t('quality.param_deviation_processparamcasepanel.text_9713a5277376') }}</CompatRadioButton>
      </CompatRadioGroup>
    </div>

    <CompatAlert v-if="loadError" type="error" :closable="false" data-testid="param-case-load-error">
      {{ loadError }}
      <UButton variant="link" color="error" data-testid="param-case-retry" @click="loadCases">{{ t('quality.param_deviation_processparamcasepanel.action_b8784c8dd563') }}</UButton>
    </CompatAlert>
    <UEmpty v-else-if="!loading && rows.length === 0" :description="emptyDescription" data-testid="param-case-empty" />

    <CompatTable class="cs-table" v-else v-loading="loading" :data="rows" stripe data-testid="param-case-table">
      <CompatTableColumn :label="t('quality.param_deviation_processparamcasepanel.label_5d3997d3b6a1')" min-width="190">
        <template #default="{ row }">
          <div>{{ row.processName || '—' }}</div>
          <small>{{ row.paramLabel || row.paramKey }}<span v-if="row.unit">（{{ row.unit }}）</span></small>
        </template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('quality.param_deviation_processparamcasepanel.label_a4152d73d258')" min-width="140">
        <template #default="{ row }">{{ row.batchNumber || '—' }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('quality.param_deviation_processparamcasepanel.label_6b404fc422f9')" width="85">
        <template #default="{ row }"><CompatTag :type="row.status === 'HIGH' ? 'danger' : row.status === 'OK' ? 'success' : 'warning'">{{ statusLabel(row.status) }}</CompatTag></template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('quality.param_deviation_processparamcasepanel.label_59eb8d03efea')" width="105">
        <template #default="{ row }">{{ stageLabel(row) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('quality.param_deviation_processparamcasepanel.label_a525346277ed')" min-width="120">
        <template #default="{ row }">{{ row.ownerName || t('quality.param_deviation_processparamcasepanel.text_7409a608060f') }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('quality.param_deviation_processparamcasepanel.label_ed31fbb483ee')" width="100" fixed="right">
        <template #default="{ row }">
          <UButton variant="link" color="primary" :data-testid="`param-case-open-${row.id}`" @click="openDetail(row)">{{ t('quality.param_deviation_processparamcasepanel.action_db8db0530432') }}</UButton>
        </template>
      </CompatTableColumn>
    </CompatTable>

    <div v-if="!loadError && !loading" class="case-pagination" data-testid="param-case-pagination">
      <UButton color="neutral" variant="outline" size="sm" :disabled="casePage === 0 || loading" data-testid="param-case-prev" @click="previousCasePage">{{ t('quality.param_deviation_processparamcasepanel.action_c9b9ae7a6144') }}</UButton>
      <span>{{ t('quality.param_deviation_processparamcasepanel.text_af50a0fe2a50') }} {{ casePage + 1 }} {{ t('quality.param_deviation_processparamcasepanel.text_d24d3c99460c') }}</span>
      <UButton color="neutral" variant="outline" size="sm" :disabled="loading" data-testid="param-case-next" @click="nextCasePage">{{ t('quality.param_deviation_processparamcasepanel.action_8a8542f69648') }}</UButton>
    </div>

    <CompatDialog
      :model-value="detail != null || detailLoading || !!detailError"
      :title="t('quality.param_deviation_processparamcasepanel.title_c6c448b5ed2f')"
      width="640px"
      @close="detail = null; detailError = ''; actionError = ''"
    >
      <div v-if="detailLoading && !detail" v-loading="true" data-testid="param-case-detail-loading" style="min-height: 120px" />
      <CompatAlert v-if="detailError" type="error" :closable="false" data-testid="param-case-detail-error">
        {{ detailError }}
        <UButton variant="link" color="error" data-testid="param-case-detail-retry" @click="refreshDetail">{{ t('quality.param_deviation_processparamcasepanel.action_b8784c8dd563') }}</UButton>
      </CompatAlert>
      <template v-if="detail">
        <div class="detail-toolbar">
          <span>{{ t('quality.param_deviation_processparamcasepanel.text_605572a44a7a') }}</span>
          <UButton variant="link" color="primary" :loading="detailLoading" data-testid="param-case-detail-refresh" @click="refreshDetail">{{ t('quality.param_deviation_processparamcasepanel.action_844dd4f9ca7d') }}</UButton>
        </div>
        <CompatDescriptions :column="2" border size="small" data-testid="param-case-detail">
          <CompatDescriptionsItem :label="t('quality.param_deviation_processparamcasepanel.label_648cd106a0b7')">{{ detail.caseView.processName || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.param_deviation_processparamcasepanel.label_9634fb0832be')">{{ detail.caseView.paramLabel || detail.caseView.paramKey }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.param_deviation_processparamcasepanel.label_1220fd233a03')">{{ valueText(detail.measuredValue, detail.caseView.unit) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.param_deviation_processparamcasepanel.label_73fc8e224248')">{{ valueText(detail.standardValue, detail.caseView.unit) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.param_deviation_processparamcasepanel.label_76cdbb839ed1')">{{ detail.rangeMin ?? '—' }} ~ {{ detail.rangeMax ?? '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.param_deviation_processparamcasepanel.label_a4152d73d258')">{{ detail.caseView.batchNumber || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.param_deviation_processparamcasepanel.label_30b7a5d7edaa')">{{ stageLabel(detail.caseView) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('quality.param_deviation_processparamcasepanel.label_5f76b2bf82dd')">{{ detail.caseView.version }}</CompatDescriptionsItem>
        </CompatDescriptions>

        <CompatAlert v-if="actionError" class="action-error" type="warning" :closable="false" data-testid="param-case-action-error">
          {{ actionError }}
        </CompatAlert>
        <CompatAlert v-if="!canWrite" class="action-error" type="info" :closable="false" data-testid="param-case-readonly">
          {{ t('quality.param_deviation_processparamcasepanel.text_615551ad1189') }}
        </CompatAlert>
        <CompatAlert v-if="isClosed" class="action-error" type="success" :closable="false" data-testid="param-case-closed">
          {{ t('quality.param_deviation_processparamcasepanel.text_286089666a3d') }}
        </CompatAlert>

        <div v-if="canAssign" class="case-actions" data-testid="param-case-actions">
          <CompatSelect
            v-model="selectedOwnerId"
            :placeholder="t('quality.param_deviation_processparamcasepanel.placeholder_002cea26709d')"
            :loading="assigneesLoading"
            :disabled="actionLoading"
            data-testid="param-case-owner"
          >
            <CompatOption v-for="user in assignees" :key="user.id" :label="`${user.name} · ${user.role}`" :value="user.id" />
          </CompatSelect>
          <UButton color="primary" :loading="actionLoading" :disabled="selectedOwnerId == null || !!assigneesError" data-testid="param-case-assign" @click="assign">{{ t('quality.param_deviation_processparamcasepanel.action_2bcdf764d3d1') }}</UButton>
          <UButton color="neutral" variant="outline" v-if="canStart" :loading="actionLoading" data-testid="param-case-start" @click="startVerify">{{ t('quality.param_deviation_processparamcasepanel.action_d4d21a0afd26') }}</UButton>
        </div>
        <p v-if="assigneesError" class="inline-error" data-testid="param-case-assignee-error">{{ assigneesError }}</p>

        <div v-if="canResolve" class="resolve-form" data-testid="param-case-resolve-form">
          <CompatSelect v-model="resolution" :placeholder="t('quality.param_deviation_processparamcasepanel.placeholder_b1aade8f9687')" data-testid="param-case-resolution">
            <CompatOption v-for="option in resolutionOptions" :key="option.value" :label="option.label" :value="option.value" />
          </CompatSelect>
          <CompatInput v-model="resolutionNote" type="textarea" :rows="3" maxlength="1000" show-word-limit :placeholder="t('quality.param_deviation_processparamcasepanel.placeholder_01a20f15fb57')" data-testid="param-case-note" />
          <UButton color="primary" :loading="actionLoading" :disabled="!resolution || !resolutionNote.trim()" data-testid="param-case-resolve" @click="resolveCase">{{ t('quality.param_deviation_processparamcasepanel.action_82b4bff95246') }}</UButton>
        </div>
        <div v-else-if="detail.resolutionNote" class="resolution-readback" data-testid="param-case-resolution-readback">
          {{ t('quality.param_deviation_processparamcasepanel.text_5768dd0bb384') }}{{ resolutionOptions.find(option => option.value === detail?.resolutionCode)?.label || detail.resolutionCode || '—' }}{{ t('quality.param_deviation_processparamcasepanel.text_4326e71a0fe8') }}{{ detail.resolutionNote }}
        </div>
      </template>
    </CompatDialog>
  </section>
</template>

<style scoped>
.case-panel { margin-top: 28px; padding: 16px 20px 20px; border: 1px solid var(--cs-border); border-radius: var(--cs-radius); background: var(--cs-surface); }
.panel-header { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; margin-bottom: 12px; }
.panel-header h3 { margin: 0 0 4px; font-size: 16px; color: var(--cs-text); }
.panel-header p { margin: 0; color: var(--cs-muted); font-size: 12px; line-height: 1.5; }
.case-filter-row { display: flex; align-items: center; gap: 10px; margin: 4px 0 12px; }
.filter-label { color: var(--cs-muted); font-size: 13px; }
.case-pagination { display: flex; align-items: center; justify-content: flex-end; gap: 12px; margin-top: 12px; color: var(--cs-muted); font-size: 13px; }
.detail-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 10px; color: var(--cs-muted); font-size: 12px; }
.case-actions { display: flex; align-items: center; gap: 8px; margin-top: 16px; }
.case-actions .el-select { width: 250px; }
.resolve-form { display: grid; gap: 10px; margin-top: 16px; }
.resolve-form .el-select { width: 260px; }
.action-error { margin-top: 12px; }
.inline-error { margin: 8px 0 0; color: var(--cs-danger); font-size: 12px; }
.resolution-readback { margin-top: 16px; padding: 10px 12px; color: var(--cs-muted); background: var(--cs-surface-subtle); border-radius: 4px; line-height: 1.6; }
/* Element 表格对齐 cs 表格：表头 32 / 12px / 500 / 浅底，行内 13px */
small { color: var(--cs-muted); }
</style>
