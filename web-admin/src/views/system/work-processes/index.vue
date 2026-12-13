<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { ref, computed, onMounted, reactive, watch } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Plus, Refresh, Warning } from '@element-plus/icons-vue';
import { handleCatchError } from '@/utils/errorToast';
import { formatDateTime } from '@/utils/dateFormat';
import WorkProcessAIChatPanel from './WorkProcessAIChatPanel.vue';
import WorkProcessCustomFieldsDialog from './WorkProcessCustomFieldsDialog.vue';
import SopFilesDrawer from '@/components/attachment/SopFilesDrawer.vue';
import { canManageProcessSop } from '@/components/attachment/sopPermissions';
import {
  getWorkProcesses, createWorkProcess, updateWorkProcess,
  deleteWorkProcess, toggleWorkProcessStatus, getWorkProcessDuplicates,
  governWorkProcessDuplicates, getWorkProcessCategories,
  type WorkProcessItem, type WorkProcessDuplicateGroup, type ProcessSheetCustomFieldDef,
  type WorkProcessOutputMaterialKind, type WorkProcessGovernanceMode,
} from '@/api/processProduction';
import {
  WORK_PROCESS_OUTPUT_KIND_OPTIONS,
  normalizeOutputMaterialKind,
  usesSemiFinishedCode,
} from './workProcessOutputKind';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('system'));
const canEditCustomFields = computed(() => Boolean(factoryId.value)
  && permissionStore.canWrite('production')
  && authStore.hasMinLevel(10));

// SOP 文件: 谁进得了这个页面谁就能看；上传 / 删除只给 工厂总监 / 生产经理 / 车间主任 (与后端同口径)
const canManageSop = computed(() => canManageProcessSop(authStore.currentRole, permissionStore.canWrite('production')));
const sopDrawerVisible = ref(false);
const sopRow = ref<WorkProcessItem | null>(null);

function openSop(row: WorkProcessItem): void {
  if (!row.id) return;
  sopRow.value = row;
  sopDrawerVisible.value = true;
}

const loading = ref(false);
const allData = ref<WorkProcessItem[]>([]);
const pagination = ref({ page: 1, size: 20, total: 0 });
const searchKeyword = ref('');

const customFieldsDialogVisible = ref(false);
const customFieldsRow = ref<WorkProcessItem | null>(null);

function openCustomFields(row: WorkProcessItem): void {
  if (!canEditCustomFields.value || !factoryId.value || !row.id) return;
  customFieldsRow.value = row;
  customFieldsDialogVisible.value = true;
}

function handleCustomFieldsSaved(schema: ProcessSheetCustomFieldDef[]): void {
  if (!customFieldsRow.value) return;
  customFieldsRow.value.customFieldSchema = schema;
  void loadData();
}

watch(factoryId, () => {
  customFieldsDialogVisible.value = false;
  customFieldsRow.value = null;
});

// 筛选（实时按当前数据里的类别/默认产出类型生成选项，非固定枚举）
const filterCategory = ref('');
const filterOutputKind = ref<'' | 'SEMI' | 'FINISHED'>('');
const filterStatus = ref<'' | 'ACTIVE' | 'INACTIVE'>('');

const categoryOptions = computed(() => {
  const set = new Set(allData.value.map(r => r.processCategory).filter((v): v is string => !!v));
  return Array.from(set).sort();
});
// 产出类型本质二元 (半成品/成品), 但仍按"当前数据里实际存在哪种"决定要不要显示该选项
const outputKindOptions = computed(() => {
  const opts: Array<{ value: 'SEMI' | 'FINISHED'; label: string }> = [];
  const hasSemi = allData.value.some(r => usesSemiFinishedCode(normalizeOutputMaterialKind(r.defaultOutputMaterialKind)));
  const hasFinished = allData.value.some(r => !usesSemiFinishedCode(normalizeOutputMaterialKind(r.defaultOutputMaterialKind)));
  if (hasSemi) opts.push({ value: 'SEMI', get label() { return t('production.work_processes_index.text_763f1c2543bd'); } });
  if (hasFinished) opts.push({ value: 'FINISHED', get label() { return t('production.work_processes_index.text_55bf161cae0a'); } });
  return opts;
});

const filteredData = computed(() => allData.value.filter(row => {
  const keyword = searchKeyword.value.trim().toLocaleLowerCase();
  if (keyword && ![
    row.processName,
    row.processCategory,
    row.id,
  ].some(value => String(value || '').toLocaleLowerCase().includes(keyword))) return false;
  if (filterCategory.value && row.processCategory !== filterCategory.value) return false;
  if (filterOutputKind.value) {
    const isSemi = usesSemiFinishedCode(normalizeOutputMaterialKind(row.defaultOutputMaterialKind));
    if (filterOutputKind.value === 'SEMI' && !isSemi) return false;
    if (filterOutputKind.value === 'FINISHED' && isSemi) return false;
  }
  if (filterStatus.value === 'ACTIVE' && !row.isActive) return false;
  if (filterStatus.value === 'INACTIVE' && row.isActive) return false;
  return true;
}));

const tableData = computed(() => {
  const start = (pagination.value.page - 1) * pagination.value.size;
  return filteredData.value.slice(start, start + pagination.value.size);
});

function handleFilterChange() {
  pagination.value.page = 1;
}

function handleFilterReset() {
  filterCategory.value = '';
  filterOutputKind.value = '';
  filterStatus.value = '';
  searchKeyword.value = '';
  pagination.value.page = 1;
}

// Dialog
const dialogVisible = ref(false);
const dialogTitle = ref(t('production.work_processes_index.text_deadaf619c4b'));
const isEditing = ref(false);
const formRef = ref();
const submitting = ref(false);

const processCategoryOptions = ref<string[]>([]);
const categoryDialogVisible = ref(false);
const newCategoryName = ref('');
const categoryCreateError = ref('');
const isNewCategory = ref(false);

type WorkProcessForm = Partial<WorkProcessItem>;

const formData = reactive<WorkProcessForm>({
  id: '',
  processName: '',
  processCategory: '',
  estimatedMinutes: null,
  standardYieldMin: null,
  standardYieldMax: null,
  needsInput: true,
  defaultOutputMaterialKind: normalizeOutputMaterialKind(undefined),
  semiFinishedOutputCode: null,
  standardHourlyRate: null
});

const showSemiFinishedCode = computed(() => usesSemiFinishedCode(
  normalizeOutputMaterialKind(formData.defaultOutputMaterialKind),
));
const advancedSettings = ref<string[]>([]);
const exactNameDuplicate = computed(() => {
  const name = formData.processName?.trim().toLocaleLowerCase();
  if (!name) return null;
  return allData.value.find((item) =>
    item.id !== formData.id && item.processName.trim().toLocaleLowerCase() === name,
  ) ?? null;
});

function queryProcessNames(query: string, callback: (items: Array<{ value: string }>) => void): void {
  const normalizedQuery = query.trim().toLocaleLowerCase();
  const names = new Set(
    allData.value
      .filter((item) => !formData.processCategory || item.processCategory === formData.processCategory)
      .map((item) => item.processName.trim())
      .filter(Boolean),
  );
  callback(Array.from(names)
    .filter((name) => !normalizedQuery || name.toLocaleLowerCase().includes(normalizedQuery))
    .map((value) => ({ value })));
}

function normalizeCategory(value: string): string {
  return value.normalize('NFKC').trim().replace(/\s+/g, ' ');
}

function openCategoryDialog(): void {
  newCategoryName.value = '';
  categoryCreateError.value = '';
  categoryDialogVisible.value = true;
}

function confirmNewCategory(): void {
  const normalized = normalizeCategory(newCategoryName.value);
  if (!normalized) {
    categoryCreateError.value = t('production.work_processes_index.text_c38bdf631fef');
    return;
  }
  const duplicate = processCategoryOptions.value.find(
    category => normalizeCategory(category).toLocaleLowerCase() === normalized.toLocaleLowerCase(),
  );
  if (duplicate) {
    formData.processCategory = duplicate;
    isNewCategory.value = false;
    categoryCreateError.value = t('production.work_processes_index.text_e085a14519ce', [duplicate]);
    return;
  }
  formData.processCategory = normalized;
  isNewCategory.value = true;
  categoryDialogVisible.value = false;
}

function handleCategoryChange(value: string): void {
  if (value === '__CREATE_CATEGORY__') {
    formData.processCategory = '';
    openCategoryDialog();
    return;
  }
  isNewCategory.value = false;
}

// P0-3: 百分比 ↔ 小数转换 (表单按百分比录入, payload 存小数 0.0001..99.9999)
const minPct = computed<number | null>({
  get: () => formData.standardYieldMin != null ? +(formData.standardYieldMin * 100).toFixed(2) : null,
  set: (v) => { formData.standardYieldMin = v != null ? +(v / 100).toFixed(4) : null; }
});
const maxPct = computed<number | null>({
  get: () => formData.standardYieldMax != null ? +(formData.standardYieldMax * 100).toFixed(2) : null,
  set: (v) => { formData.standardYieldMax = v != null ? +(v / 100).toFixed(4) : null; }
});

const formRules = {
  processName: [
    { required: true, get message() { return t('production.work_processes_index.text_f054e2059c3a'); }, trigger: 'blur' },
    { max: 100, get message() { return t('production.work_processes_index.text_35680c4e02dd'); }, trigger: 'blur' }
  ],
  processCategory: [
    { required: true, get message() { return t('production.work_processes_index.text_53e05df687a6'); }, trigger: ['blur', 'change'] }
  ],
  defaultOutputMaterialKind: [
    { required: true, get message() { return t('production.work_processes_index.text_737fb860d509'); }, trigger: 'change' }
  ],
  standardYieldMax: [
    {
      validator: (_r: unknown, _v: unknown, cb: (e?: Error) => void) => {
        if (formData.standardYieldMin != null && formData.standardYieldMax != null
          && formData.standardYieldMax <= formData.standardYieldMin) {
          cb(new Error(t('production.work_processes_index.text_c4b56cbe9d04')));
        } else {
          cb();
        }
      },
      trigger: 'blur'
    }
  ],
  semiFinishedOutputCode: [
    {
      validator: (_r: unknown, value: string | null, cb: (e?: Error) => void) => {
        if (value && value.length > 50) {
          cb(new Error(t('production.work_processes_index.text_0a0a6ead9567')));
          return;
        }
        cb();
      },
      trigger: 'blur'
    }
  ]
};

// C5: duplicate detection
const dupGroups = ref<WorkProcessDuplicateGroup[]>([]);
const dupLoading = ref(false);
const dupPanelVisible = ref(false);
const duplicateMasters = reactive<Record<number, string>>({});
const governingGroup = ref<number | null>(null);

async function handleDetectDuplicates() {
  if (!factoryId.value) return;
  dupLoading.value = true;
  dupPanelVisible.value = true;
  try {
    const response = await getWorkProcessDuplicates(factoryId.value);
    if (response.success && response.data) {
      dupGroups.value = response.data;
      dupGroups.value.forEach((group, index) => {
        if (!duplicateMasters[index] && group.members.length > 0) {
          duplicateMasters[index] = [...group.members]
            .sort((left, right) => {
              const leftRefs = (left.referenceStats?.skuAssociationCount || 0)
                + (left.referenceStats?.workflowVersionCount || 0)
                + (left.referenceStats?.productionTaskCount || 0);
              const rightRefs = (right.referenceStats?.skuAssociationCount || 0)
                + (right.referenceStats?.workflowVersionCount || 0)
                + (right.referenceStats?.productionTaskCount || 0);
              return rightRefs - leftRefs || left.createdAt.localeCompare(right.createdAt);
            })[0]?.id || '';
        }
      });
      if (dupGroups.value.length === 0) {
        ElMessage.success(t('production.work_processes_index.text_0f2ad2d84e71'));
        dupPanelVisible.value = false;
      }
    }
  } catch (e) {
    handleCatchError(e, t('production.work_processes_index.text_22836f48921a'));
    dupPanelVisible.value = false;
  } finally {
    dupLoading.value = false;
  }
}

async function governDuplicateGroup(
  group: WorkProcessDuplicateGroup,
  groupIndex: number,
  mode: WorkProcessGovernanceMode,
) {
  if (!factoryId.value || !duplicateMasters[groupIndex]) return;
  const masterId = duplicateMasters[groupIndex];
  const duplicateIds = group.members.filter(member => member.id !== masterId).map(member => member.id);
  const action = mode === 'MERGE' ? t('production.work_processes_index.text_a930136c9ac9') : t('production.work_processes_index.text_8839810b5f3c');
  try {
    await ElMessageBox.confirm(
      t('production.work_processes_index.text_29786f776e86', [masterId, action]),
      t('production.work_processes_index.text_ccecd4726c03', [action]),
      { type: 'warning', confirmButtonText: action },
    );
    governingGroup.value = groupIndex;
    await governWorkProcessDuplicates(factoryId.value, {
      masterProcessId: masterId,
      duplicateProcessIds: duplicateIds,
      mode,
      idempotencyKey: `web-wp-govern-${mode}-${masterId}-${Date.now()}`,
      reason: '工序主数据重复治理，仅影响未来选择',
    });
    ElMessage.success(t('production.work_processes_index.text_15ef5a5a3867', [action]));
    await loadData();
    await handleDetectDuplicates();
  } catch (error) {
    if (error !== 'cancel') handleCatchError(error, t('production.work_processes_index.text_d9d08a16d0a5', [action]));
  } finally {
    governingGroup.value = null;
  }
}

async function handleAiApplied(): Promise<void> {
  await loadData();
  if (dupPanelVisible.value) {
    await handleDetectDuplicates();
  }
}

onMounted((): void => { void loadData(); });

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    // 全量拉取 (工序目录条目数有限, 非高基数表) 供筛选下拉的"当前有的"选项 + 客户端筛选/分页用。
    const [response, categoryResponse] = await Promise.all([
      getWorkProcesses(factoryId.value, {
        page: 1,
        size: 1000,
        sortBy: 'processName',
        sortDirection: 'ASC'
      }),
      getWorkProcessCategories(factoryId.value),
    ]);
    if (response.success && response.data) {
      allData.value = response.data.content || [];
      pagination.value.page = 1;
    }
    if (categoryResponse.success && categoryResponse.data) {
      processCategoryOptions.value = categoryResponse.data;
    }
  } catch (e) {
    // UX polish (2026-05-20): interceptor handles 4xx/5xx with backend message;
    // fallback only for network errors (避免双 toast).
    handleCatchError(e, t('production.work_processes_index.text_4bcbf20e9985'));
  } finally {
    loading.value = false;
  }
}

function handleAdd() {
  dialogTitle.value = t('production.work_processes_index.text_deadaf619c4b');
  isEditing.value = false;
  Object.assign(formData, {
    id: '', processName: '', processCategory: '',
    estimatedMinutes: null,
    standardYieldMin: null, standardYieldMax: null, needsInput: true,
    defaultOutputMaterialKind: normalizeOutputMaterialKind(undefined),
    semiFinishedOutputCode: null,
    standardHourlyRate: null
  });
  isNewCategory.value = false;
  advancedSettings.value = [];
  dialogVisible.value = true;
}

function handleEdit(row: WorkProcessItem) {
  dialogTitle.value = t('production.work_processes_index.text_9a1e7f87f764');
  isEditing.value = true;
  const outputKind = normalizeOutputMaterialKind(row.defaultOutputMaterialKind);
  Object.assign(formData, {
    ...row,
    defaultOutputMaterialKind: outputKind,
    semiFinishedOutputCode: usesSemiFinishedCode(outputKind) ? semiOutputCodeOf(row) : null,
  });
  isNewCategory.value = false;
  advancedSettings.value = [];
  dialogVisible.value = true;
}

async function handleSubmit() {
  const valid = await formRef.value?.validate().catch(() => false);
  if (!valid || !factoryId.value) return;
  if (exactNameDuplicate.value) {
    ElMessage.error(t('production.work_processes_index.text_47001d4ec3ca', [exactNameDuplicate.value.processName]));
    return;
  }

  submitting.value = true;
  try {
    const outputKind = normalizeOutputMaterialKind(formData.defaultOutputMaterialKind);
    const semiCode = usesSemiFinishedCode(outputKind)
      ? normalizeSemiOutputCode(formData.semiFinishedOutputCode)
      : null;
    const payload = {
      ...formData,
      createCategory: isNewCategory.value,
      defaultOutputMaterialKind: outputKind,
      semiFinishedOutputCode: semiCode,
    };
    const outputKindLabel = usesSemiFinishedCode(outputKind) ? t('production.work_processes_index.text_763f1c2543bd') : t('production.work_processes_index.text_55bf161cae0a');
    if (isEditing.value && formData.id) {
      await updateWorkProcess(factoryId.value, formData.id, payload);
      ElMessage.success(t('production.work_processes_index.text_d803d01ed843', [outputKindLabel]));
    } else {
      await createWorkProcess(factoryId.value, payload);
      ElMessage.success(t('production.work_processes_index.text_f39ee64cf59f', [outputKindLabel]));
    }
    dialogVisible.value = false;
    loadData();
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[操作失败]', e);
  } finally {
    submitting.value = false;
  }
}

async function handleDelete(row: WorkProcessItem) {
  if (!factoryId.value) return;
  try {
    await ElMessageBox.confirm(t('production.work_processes_index.text_8b6aeb75497c', [row.processName]), t('production.work_processes_index.text_fe43bc43c294'), {
      type: 'warning'
    });
    await deleteWorkProcess(factoryId.value, row.id);
    ElMessage.success(t('production.work_processes_index.text_077a6d37719a'));
    loadData();
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    if (e !== 'cancel') console.error('[失败]', e);
  }
}

async function handleToggle(row: WorkProcessItem) {
  if (!factoryId.value) return;
  try {
    await toggleWorkProcessStatus(factoryId.value, row.id);
    ElMessage.success(row.isActive ? t('production.work_processes_index.text_bc5a87a757a5') : t('production.work_processes_index.text_dfb802238b38'));
    loadData();
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[操作失败]', e);
  }
}

function handlePageChange(page: number) {
  pagination.value.page = page;
}

function semiOutputCodeOf(row: WorkProcessItem): string | null {
  return normalizeSemiOutputCode(row.semiFinishedOutputCode);
}

function outputKindOf(row: WorkProcessItem): WorkProcessOutputMaterialKind {
  return normalizeOutputMaterialKind(row.defaultOutputMaterialKind);
}

function handleOutputKindChange(kind: WorkProcessOutputMaterialKind): void {
  const normalizedKind = normalizeOutputMaterialKind(kind);
  formData.defaultOutputMaterialKind = normalizedKind;
  if (!usesSemiFinishedCode(normalizedKind)) {
    formData.semiFinishedOutputCode = null;
  }
}

function normalizeSemiOutputCode(value?: string | null): string | null {
  const trimmed = value?.trim();
  return trimmed || null;
}

</script>

<template>
  <div class="page-container">
    <el-card>
      <div class="toolbar">
        <div class="toolbar-left">
          <h2 style="margin: 0">{{ t('production.work_processes_index.text_07ca11f4e121') }}</h2>
          <el-tag type="info">{{ factoryId }}</el-tag>
        </div>
        <div class="toolbar-right">
          <el-button :icon="Refresh" @click="loadData" />
          <!-- C5: duplicate detection -->
          <el-button :icon="Warning" :loading="dupLoading" @click="handleDetectDuplicates">
            {{ t('production.work_processes_index.text_dde8ddb05d72') }}
          </el-button>
          <el-button v-if="canWrite" type="primary" :icon="Plus" @click="handleAdd">
            {{ t('production.work_processes_index.text_deadaf619c4b') }}
          </el-button>
        </div>
      </div>
    </el-card>

    <WorkProcessAIChatPanel
      v-if="canWrite && factoryId"
      :factory-id="factoryId"
      @applied="handleAiApplied"
    />

    <!-- C5: Duplicate clusters panel -->
    <el-card v-if="dupPanelVisible" style="margin-top: 16px; border: 1px solid #faad14">
      <template #header>
        <div style="display: flex; justify-content: space-between; align-items: center">
          <span style="font-weight: 600; color: #e6a23c">
            <el-icon style="vertical-align: middle; margin-right: 4px"><Warning /></el-icon>
            {{ t('production.work_processes_index.text_0259eebf57c8') }} {{ dupGroups.length }} {{ t('production.work_processes_index.text_ee731e4e10b9') }}
          </span>
          <el-button text size="small" @click="dupPanelVisible = false">{{ t('production.work_processes_index.text_3fd47edce45b') }}</el-button>
        </div>
      </template>

      <div v-for="(group, gi) in dupGroups" :key="gi" class="dup-group">
        <div class="dup-group-title">
          {{ t('production.work_processes_index.text_c61c3e95d8b3') }}{{ gi + 1 }}：
          <el-tag size="small">{{ group.processName }}</el-tag>
          <el-tag v-if="group.processCategory" size="small" type="info" style="margin-left: 4px">
            {{ group.processCategory }}
          </el-tag>
          <span class="text-muted" style="margin-left: 8px; font-size: 12px">
            {{ group.members.length }} {{ t('production.work_processes_index.text_6193553411e8') }}
          </span>
          <div v-if="canWrite" class="dup-actions">
            <el-button
              type="primary"
              size="small"
              :loading="governingGroup === gi"
              @click="governDuplicateGroup(group, gi, 'MERGE')"
            >{{ t('production.work_processes_index.text_a930136c9ac9') }}</el-button>
            <el-button
              type="warning"
              size="small"
              :loading="governingGroup === gi"
              @click="governDuplicateGroup(group, gi, 'DEACTIVATE_OTHERS')"
            >{{ t('production.work_processes_index.text_8839810b5f3c') }}</el-button>
          </div>
        </div>
        <el-table :data="group.members" size="small" style="margin-top: 8px">
          <el-table-column :label="t('production.work_processes_index.text_c19cf2bb7554')" width="78" v-if="canWrite">
            <template #default="{ row }">
              <el-radio v-model="duplicateMasters[gi]" :value="row.id" :aria-label="t('production.work_processes_index.text_cd11bf3b5b2a')" />
            </template>
          </el-table-column>
          <el-table-column prop="id" label="ID" width="220" />
          <el-table-column prop="processName" :label="t('production.work_processes_index.text_d44e9b3d3b31')" min-width="100" />
          <el-table-column prop="processCategory" :label="t('production.work_processes_index.text_0d12cbd6562b')" width="90" />
          <el-table-column prop="createdAt" :label="t('production.work_processes_index.text_07ec86e0f1d4')" width="165" />
          <el-table-column :label="t('production.work_processes_index.text_e0ec651f0dae')" min-width="220">
            <template #default="{ row }">
              SKU {{ row.referenceStats?.skuAssociationCount || 0 }} ·
              Workflow {{ row.referenceStats?.workflowVersionCount || 0 }} {{ t('production.work_processes_index.text_d6392541e990') }} {{ row.referenceStats?.productionTaskCount || 0 }}
            </template>
          </el-table-column>
          <el-table-column prop="isActive" :label="t('production.work_processes_index.text_6320b4a8722a')" width="70">
            <template #default="{ row }">
              <el-tag :type="row.isActive ? 'success' : 'info'" size="small">
                {{ row.isActive ? t('production.work_processes_index.text_f4f0ead1116b') : t('production.work_processes_index.text_7df5c456c765') }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </el-card>

    <el-card style="margin-top: 16px">
          <!-- 筛选：按当前数据里的类别/默认产出类型生成选项，非固定枚举 -->
      <div class="filter-bar">
        <el-input
          v-model="searchKeyword"
          clearable
          :placeholder="t('production.work_processes_index.text_13e3a0e911c1')"
          style="width: 260px"
          @input="handleFilterChange"
        />
        <el-select
          v-model="filterCategory"
          :placeholder="t('production.work_processes_index.text_33f222a36926')"
          clearable
          style="width: 140px"
          @change="handleFilterChange"
        >
          <el-option v-for="cat in categoryOptions" :key="cat" :label="cat" :value="cat" />
        </el-select>
        <el-select
          v-model="filterOutputKind"
          :placeholder="t('production.work_processes_index.text_e674e314c075')"
          clearable
          style="width: 140px"
          @change="handleFilterChange"
        >
          <el-option v-for="opt in outputKindOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
        </el-select>
        <el-select
          v-model="filterStatus"
          :placeholder="t('production.work_processes_index.text_0a379c1e7398')"
          clearable
          style="width: 120px"
          @change="handleFilterChange"
        >
          <el-option :label="t('production.work_processes_index.text_f4f0ead1116b')" value="ACTIVE" />
          <el-option :label="t('production.work_processes_index.text_7df5c456c765')" value="INACTIVE" />
        </el-select>
        <el-button :icon="Refresh" @click="handleFilterReset">{{ t('production.work_processes_index.text_cb5d682bac3d') }}</el-button>
      </div>

      <el-table :data="tableData" v-loading="loading" stripe>
        <el-table-column prop="processName" :label="t('production.work_processes_index.text_b2d4837fbf2c')" min-width="120" />
        <el-table-column prop="processCategory" :label="t('production.work_processes_index.text_0d12cbd6562b')" width="100">
          <template #default="{ row }">
            <el-tag v-if="row.processCategory" size="small">{{ row.processCategory }}</el-tag>
            <span v-else class="text-muted">-</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('production.work_processes_index.text_1532b344f38f')" width="130">
          <template #default="{ row }">
            <el-tag v-if="usesSemiFinishedCode(outputKindOf(row))" type="success" size="small">{{ t('production.work_processes_index.text_763f1c2543bd') }}</el-tag>
            <el-tag v-else size="small">{{ t('production.work_processes_index.text_55bf161cae0a') }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('production.work_processes_index.text_ec72c7dc86e0')" width="130">
          <template #default="{ row }">
            <span v-if="row.standardYieldMin != null && row.standardYieldMax != null">
              {{ (row.standardYieldMin * 100).toFixed(0) }}%~{{ (row.standardYieldMax * 100).toFixed(0) }}%
            </span>
            <el-tag v-else type="warning" size="small">{{ t('production.work_processes_index.text_80a57e03f071') }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="estimatedMinutes" :label="t('production.work_processes_index.text_434595350db4')" width="130">
          <template #default="{ row }">
            {{ row.estimatedMinutes ?? '-' }}
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" :label="t('production.work_processes_index.text_07ec86e0f1d4')" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column prop="isActive" :label="t('production.work_processes_index.text_6320b4a8722a')" width="80">
          <template #default="{ row }">
            <el-tag :type="row.isActive ? 'success' : 'info'" size="small">
              {{ row.isActive ? t('production.work_processes_index.text_f4f0ead1116b') : t('production.work_processes_index.text_7df5c456c765') }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('production.work_processes_index.text_ed31fbb483ee')" width="200" fixed="right" v-if="canWrite">
          <template #default="{ row }">
            <el-button type="primary" text size="small" @click="handleEdit(row)">{{ t('production.work_processes_index.text_051836569928') }}</el-button>
            <el-button type="warning" text size="small" @click="handleToggle(row)">
              {{ row.isActive ? t('production.work_processes_index.text_7df5c456c765') : t('production.work_processes_index.text_f4f0ead1116b') }}
            </el-button>
            <el-button type="danger" text size="small" @click="handleDelete(row)">{{ t('production.work_processes_index.text_2f9daa828907') }}</el-button>
          </template>
        </el-table-column>
        <el-table-column label="SOP" width="90" fixed="right">
          <template #default="{ row }">
            <el-button
              type="primary"
              text
              size="small"
              data-testid="work-process-sop-button"
              @click="openSop(row)"
            >{{ t('production.work_processes_index.text_e7b183f432b9') }}</el-button>
          </template>
        </el-table-column>
        <el-table-column :label="t('production.work_processes_index.text_7be80bff7cd8')" width="110" fixed="right" v-if="canEditCustomFields">
          <template #default="{ row }">
            <el-button
              type="primary"
              text
              size="small"
              data-testid="work-process-custom-fields-button"
              @click="openCustomFields(row)"
            >{{ t('production.work_processes_index.text_7be80bff7cd8') }}</el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-pagination
        v-if="filteredData.length > 0"
        style="margin-top: 16px; justify-content: flex-end"
        :current-page="pagination.page"
        :page-size="pagination.size"
        :total="filteredData.length"
        layout="total, prev, pager, next"
        @current-change="handlePageChange"
      />
    </el-card>

    <!-- Form Dialog -->
    <el-dialog v-model="dialogVisible" :title="dialogTitle" width="620px" :close-on-click-modal="false">
      <el-form ref="formRef" :model="formData" :rules="formRules" label-width="130px">
        <el-alert
          :title="t('production.work_processes_index.text_a9277155866d')"
          type="info"
          :closable="false"
          show-icon
          style="margin-bottom: 16px"
        />
        <el-form-item :label="t('production.work_processes_index.text_b2d4837fbf2c')" prop="processName">
          <el-autocomplete
            v-model="formData.processName"
            :fetch-suggestions="queryProcessNames"
            :placeholder="t('production.work_processes_index.text_b75da6b89254')"
            clearable
            style="width: 100%"
          />
          <el-alert
            v-if="exactNameDuplicate"
            class="exact-duplicate-alert"
            type="error"
            :closable="false"
            show-icon
            :title="t('production.work_processes_index.text_738bbf3a1694', [exactNameDuplicate.processName])"
          />
        </el-form-item>
        <el-form-item :label="t('production.work_processes_index.text_219a24192c0d')" prop="processCategory">
          <el-select
            v-model="formData.processCategory"
            filterable
            :placeholder="t('production.work_processes_index.text_90889af5f69e')"
            clearable
            style="width: 100%"
            @change="handleCategoryChange"
          >
            <el-option
              class="create-category-option"
              :label="t('production.work_processes_index.text_b25f517e48c6')"
              value="__CREATE_CATEGORY__"
            />
            <el-option
              v-for="category in processCategoryOptions"
              :key="category"
              :label="category"
              :value="category"
            />
          </el-select>
          <span class="form-hint">{{ t('production.work_processes_index.text_91c8c178cca1') }}</span>
        </el-form-item>
        <el-form-item :label="t('production.work_processes_index.text_1532b344f38f')" prop="defaultOutputMaterialKind">
          <el-radio-group
            v-model="formData.defaultOutputMaterialKind"
            @change="handleOutputKindChange"
          >
            <el-radio
              v-for="option in WORK_PROCESS_OUTPUT_KIND_OPTIONS"
              :key="option.value"
              :value="option.value"
            >
              {{ option.label }}
            </el-radio>
          </el-radio-group>
          <span class="form-hint">{{ t('production.work_processes_index.text_270b138804b1') }}</span>
        </el-form-item>

        <el-collapse v-model="advancedSettings" class="process-advanced">
          <el-collapse-item name="advanced" :title="t('production.work_processes_index.text_7ac518f6bec2')">
            <el-form-item :label="t('production.work_processes_index.text_94114f74a978')">
              <el-input-number v-model="formData.estimatedMinutes" :min="1" :placeholder="t('production.work_processes_index.text_bd957bc497aa')" style="width: 100%" />
            </el-form-item>
            <el-form-item :label="t('production.work_processes_index.text_dc4555d477ce')" prop="standardYieldMin">
              <el-input-number v-model="minPct" :min="0.01" :max="999.99" :step="5" :precision="2"
                :placeholder="t('production.work_processes_index.text_a22cbd73e8b8')" style="width: 100%" />
              <span class="form-hint">{{ t('production.work_processes_index.text_ced51d5dfe72') }}</span>
            </el-form-item>
            <el-form-item :label="t('production.work_processes_index.text_7e6d3312a158')" prop="standardYieldMax">
              <el-input-number v-model="maxPct" :min="0.01" :max="999.99" :step="5" :precision="2"
                :placeholder="t('production.work_processes_index.text_ccba0a95e220')" style="width: 100%" />
              <!-- ⛔ 不要在这里写死容差百分比: 容差是工厂可配的 (系统设置 → 生产设置),
                   本页拿不到它, 写一个数字就是把「配置值」冒充成「常量」告诉用户。 -->
              <span class="form-hint">{{ t('production.work_processes_index.text_3f4b1fe3841f') }}</span>
            </el-form-item>
            <el-form-item :label="t('production.work_processes_index.text_00cb9445ebb8')">
              <el-switch v-model="formData.needsInput" />
              <span class="form-hint">{{ t('production.work_processes_index.text_51894cce77f7') }}</span>
            </el-form-item>
            <el-form-item v-if="showSemiFinishedCode" :label="t('production.work_processes_index.text_ee682711b20b')" prop="semiFinishedOutputCode">
              <el-input
                v-model="formData.semiFinishedOutputCode"
                maxlength="50"
                show-word-limit
                :placeholder="t('production.work_processes_index.text_c105de70b360')"
              />
            </el-form-item>
            <el-form-item :label="t('production.work_processes_index.text_f81c964584c0')" prop="standardHourlyRate">
              <el-input-number v-model="formData.standardHourlyRate" :min="0" :step="1" :precision="2"
                :placeholder="t('production.work_processes_index.text_1ca221f7e680')" style="width: 100%" />
            </el-form-item>
          </el-collapse-item>
        </el-collapse>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('production.work_processes_index.text_2cd0f3be8738') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">{{ t('production.work_processes_index.text_fac2a67ad878') }}</el-button>
      </template>
    </el-dialog>

    <SopFilesDrawer
      v-if="sopRow"
      v-model="sopDrawerVisible"
      entity-type="WORK_PROCESS"
      :entity-id="sopRow.id"
      :target-name="sopRow.processName"
      :can-write="canManageSop"
      :factory-id="factoryId"
    />

    <WorkProcessCustomFieldsDialog
      v-model="customFieldsDialogVisible"
      :factory-id="factoryId"
      :work-process="customFieldsRow"
      :can-write="canEditCustomFields"
      @saved="handleCustomFieldsSaved"
    />

    <el-dialog
      v-model="categoryDialogVisible"
      :title="t('production.work_processes_index.text_122d4d1fc30d')"
      width="440px"
      append-to-body
      :close-on-click-modal="false"
    >
      <el-form label-position="top" @submit.prevent="confirmNewCategory">
        <el-form-item :label="t('production.work_processes_index.text_99ee3c6dab48')" required :error="categoryCreateError">
          <el-input
            v-model="newCategoryName"
            maxlength="50"
            show-word-limit
            autofocus
            :placeholder="t('production.work_processes_index.text_f98ba03bfd8c')"
            @input="categoryCreateError = ''"
            @keyup.enter="confirmNewCategory"
          />
        </el-form-item>
        <el-alert
          :title="t('production.work_processes_index.text_f7d415ee5a87')"
          type="info"
          :closable="false"
          show-icon
        />
      </el-form>
      <template #footer>
        <el-button @click="categoryDialogVisible = false">{{ t('production.work_processes_index.text_2cd0f3be8738') }}</el-button>
        <el-button type="primary" @click="confirmNewCategory">{{ t('production.work_processes_index.text_eee33291914b') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page-container { padding: 20px; }
.toolbar { display: flex; justify-content: space-between; align-items: center; }
.toolbar-left { display: flex; align-items: center; gap: 12px; }
.toolbar-right { display: flex; gap: 8px; }
.filter-bar { display: flex; gap: 8px; margin-bottom: 16px; flex-wrap: wrap; }
.text-muted { color: #909399; }
.form-hint { font-size: 12px; color: #909399; margin-left: 4px; }
.exact-duplicate-alert { width: 100%; margin-top: 8px; }
.process-advanced { width: 100%; margin-top: 8px; }
/* C5: duplicate panel */
.dup-group { margin-bottom: 20px; padding-bottom: 16px; border-bottom: 1px solid #f0f0f0; }
.dup-group:last-child { border-bottom: none; margin-bottom: 0; }
.dup-group-title { font-size: 13px; font-weight: 500; }
.dup-actions { display: inline-flex; gap: 8px; margin-left: 16px; }
</style>
