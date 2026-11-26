<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { useT } from '@/i18n-pilot/useT';
import type { CsTableColumn as TableColumn } from '@/types/csTable';
import iconReturns from '@/assets/quality/icon-returns.webp';
import {
  cancelReturn, confirmReturn, createReturn, listReturns, listReturnTargets, resolveReturn,
  QUALITY_RETURN_STATUSES, QUALITY_RETURN_TARGET_TYPES, searchReturnInspections, shipReturn,
  type QualityReturnOrder, type QualityReturnStatus, type QualityReturnTarget,
  type QualityReturnTargetType, type ReturnInspection,
} from '@/api/qualityReturn';

const auth = useAuthStore();
const permissions = usePermissionStore();
const factoryId = computed(() => auth.factoryId);
const canWrite = computed(() => permissions.canWrite('quality'));
const { t } = useT();
const label = (key: string, values?: Record<string, unknown>) => t('qualityReturn.' + key, values);
const statusLabel = (status: QualityReturnStatus) => label('status.' + status);
const targetLabel = (target: QualityReturnTargetType) => label('target.' + target);

const rows = ref<QualityReturnOrder[]>([]);
const page = ref(1);
const size = 20;
const total = ref(0);
const loading = ref(false);
const submitting = ref(false);
const filterStatus = ref<QualityReturnStatus>();
const filterTarget = ref<QualityReturnTargetType>();
const statusItems = computed(() => QUALITY_RETURN_STATUSES.map(value => ({ value, label: statusLabel(value) })));
const targetItems = computed(() => QUALITY_RETURN_TARGET_TYPES.map(value => ({ value, label: targetLabel(value) })));

const columns = computed<TableColumn<QualityReturnOrder>[]>(() => [
  { accessorKey: 'returnNumber', header: label('number') },
  { id: 'targetType', header: label('targetType') },
  { id: 'targetName', header: label('recipient') },
  { accessorKey: 'quantity', header: label('quantity'), meta: { class: { th: 'text-right', td: 'text-right' } } },
  { accessorKey: 'unit', header: label('unit') },
  { accessorKey: 'reason', header: label('reason') },
  { id: 'status', header: label('statusLabel') },
  { accessorKey: 'shippingTrackingNo', header: label('tracking') },
  { accessorKey: 'resolution', header: label('resolution') },
  { accessorKey: 'createdAt', header: label('createdAt') },
  { id: 'actions', header: label('actions') },
]);

async function load() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const res = await listReturns(factoryId.value, {
      status: filterStatus.value, targetType: filterTarget.value, page: page.value, size,
    });
    if (!res.success || !res.data) return;
    rows.value = res.data.content;
    total.value = res.data.totalElements;
  } finally {
    loading.value = false;
  }
}

function changePage(next: number) {
  page.value = next;
  void load();
}

const showCreate = ref(false);
const inspectionKeyword = ref('');
const inspections = ref<ReturnInspection[]>([]);
const inspectionId = ref('');
const targets = ref<QualityReturnTarget[]>([]);
const targetKey = ref<string>();
const quantity = ref<number>(1);
const returnReason = ref('');
const findingInspections = ref(false);
const findingTargets = ref(false);
const searched = ref(false);
const sourceOptions = computed(() => targets.value.map((target, index) => ({
  label: targetLabel(target.type) + ' · ' + target.label, value: String(index),
})));
const target = computed(() => targetKey.value === undefined ? undefined : targets.value[Number(targetKey.value)]);
const max = computed(() => target.value?.maxQuantity ?? undefined);
const createValid = computed(() => !!inspectionId.value && !!target.value && Number.isFinite(quantity.value)
  && quantity.value > 0 && (max.value === undefined || quantity.value <= max.value));

function openCreate() {
  inspectionKeyword.value = '';
  inspections.value = [];
  inspectionId.value = '';
  targets.value = [];
  targetKey.value = undefined;
  quantity.value = 1;
  returnReason.value = '';
  searched.value = false;
  showCreate.value = true;
}

async function findInspections() {
  if (!inspectionKeyword.value.trim() || findingInspections.value || findingTargets.value) return;
  const factory = factoryId.value;
  findingInspections.value = true;
  inspectionId.value = '';
  inspections.value = [];
  targets.value = [];
  targetKey.value = undefined;
  searched.value = false;
  try {
    const res = await searchReturnInspections(factory, inspectionKeyword.value.trim());
    if (factory !== factoryId.value || !res.success || !res.data) return;
    inspections.value = res.data.content.filter(row => ['FAIL', 'FAILED', 'CONDITIONAL'].includes(row.result));
    searched.value = true;
  } finally {
    findingInspections.value = false;
  }
}

async function selectInspection(id: string) {
  const factory = factoryId.value;
  inspectionId.value = id;
  targetKey.value = undefined;
  targets.value = [];
  findingTargets.value = true;
  try {
    const res = await listReturnTargets(factory, id);
    if (inspectionId.value !== id || factoryId.value !== factory || !res.success || !res.data) return;
    targets.value = res.data;
  } finally {
    if (inspectionId.value === id) findingTargets.value = false;
  }
}

function inspectionLabel(row: ReturnInspection): string {
  return [row.inspectionNumber ?? label('unnumbered'), row.batchNumber, row.productName].filter(Boolean).join(' · ');
}

async function submitCreate() {
  if (!createValid.value || !target.value || submitting.value) return;
  const selected = target.value;
  submitting.value = true;
  try {
    const res = await createReturn(factoryId.value, {
      qualityInspectionId: inspectionId.value, targetType: selected.type, targetId: selected.id,
      outsourceLineId: selected.outsourceLineId, sourceBatchId: selected.sourceBatchId,
      quantity: quantity.value, unit: selected.unit, reason: returnReason.value.trim() || null,
    });
    if (!res.success) return;
    showCreate.value = false;
    ElMessage.success(label('created', { number: res.data?.returnNumber ?? '' }));
    changePage(1);
  } finally {
    submitting.value = false;
  }
}

const action = ref<'ship' | 'close' | 'void'>();
const current = ref<QualityReturnOrder>();
const tracking = ref('');
const reasonCode = ref<string>();
const detail = ref('');
const actionOpen = computed({ get: () => action.value !== undefined, set: open => { if (!open) action.value = undefined; } });
const isRework = (row: QualityReturnOrder) => row.targetType === 'SUBCONTRACT' && !!row.outsourceLineId;
const actionName = computed(() => action.value === 'ship' && current.value && isRework(current.value)
  ? label('shipRework') : action.value ? label(action.value) : '');
const reasonItems = computed(() => (action.value === 'void' ? ['duplicate', 'wrongSource', 'withdrawn'] : ['handled', 'handedOff', 'verified'])
  .concat('other').map(value => ({ value, label: label('reasonCode.' + value) })));
const actionDetail = computed(() => {
  if (!reasonCode.value) return '';
  if (reasonCode.value === 'other') return detail.value.trim();
  return label('reasonCode.' + reasonCode.value);
});

function openAction(row: QualityReturnOrder, next: 'ship' | 'close' | 'void') {
  current.value = row;
  tracking.value = '';
  reasonCode.value = undefined;
  detail.value = '';
  action.value = next;
}

async function submitAction() {
  if (!current.value || !action.value || submitting.value) return;
  const row = current.value;
  const next = action.value;
  const value = next === 'ship' ? tracking.value.trim() : actionDetail.value;
  if (!value) return;
  submitting.value = true;
  try {
    const res = next === 'ship'
      ? await shipReturn(factoryId.value, row.id, value, isRework(row))
      : await resolveReturn(factoryId.value, row.id, next, value);
    if (!res.success) return;
    ElMessage.success(statusLabel(res.data.status));
    action.value = undefined;
    await load();
  } finally {
    submitting.value = false;
  }
}

async function changeDraft(row: QualityReturnOrder, next: 'confirm' | 'cancelDraft') {
  if (submitting.value) return;
  submitting.value = true;
  try {
    try {
      await ElMessageBox.confirm(label('actionPrompt', { action: label(next), number: row.returnNumber }),
        label(next), { type: 'warning', confirmButtonText: label(next), cancelButtonText: label('cancel') });
    } catch {
      return;
    }
    const res = next === 'confirm'
      ? await confirmReturn(factoryId.value, row.id)
      : await cancelReturn(factoryId.value, row.id);
    if (res.success) await load();
  } finally {
    submitting.value = false;
  }
}

onMounted(load);
</script>

<template>
  <div class="return-list">
    <div class="cs-page-head">
      <div class="head-main">
        <img :src="iconReturns" alt="" class="head-icon" width="56" height="56">
        <h2>{{ label('title') }}</h2>
      </div>
      <div class="head-actions">
        <UButton color="neutral" variant="outline" icon="i-lucide-refresh-cw" :loading="loading" @click="load">{{ label('refresh') }}</UButton>
        <UButton v-if="canWrite" icon="i-lucide-plus" @click="openCreate">{{ label('create') }}</UButton>
      </div>
    </div>

    <section class="cs-card">
      <div class="filters">
        <USelect v-model="filterStatus" :items="statusItems" :placeholder="label('statusLabel')" class="w-44" @update:model-value="changePage(1)" />
        <USelect v-model="filterTarget" :items="targetItems" :placeholder="label('targetType')" class="w-48" @update:model-value="changePage(1)" />
        <UButton v-if="filterStatus || filterTarget" color="neutral" variant="link" size="xs"
          @click="filterStatus = undefined; filterTarget = undefined; changePage(1)">{{ label('clear') }}</UButton>
      </div>
      <UTable :data="rows" :columns="columns" :loading="loading" class="cs-table">
        <template #empty><div class="cs-empty-art"><img :src="iconReturns" alt="" width="96"><span>{{ label('empty') }}</span></div></template>
        <template #targetType-cell="{ row }">{{ targetLabel(row.original.targetType) }}</template>
        <template #targetName-cell="{ row }">{{ row.original.targetName || row.original.targetId }}</template>
        <template #status-cell="{ row }">
          <UBadge :color="row.original.status === 'VOIDED' ? 'error' : row.original.status === 'DRAFT' ? 'neutral' : row.original.status === 'CONFIRMED' ? 'warning' : 'success'" variant="soft">
            {{ statusLabel(row.original.status) }}
          </UBadge>
        </template>
        <template #actions-cell="{ row }">
          <div v-if="canWrite" class="row-actions">
            <template v-if="row.original.status === 'DRAFT'">
              <UButton color="primary" variant="link" size="xs" :disabled="submitting" @click="changeDraft(row.original, 'confirm')">{{ label('confirm') }}</UButton>
              <UButton color="error" variant="link" size="xs" :disabled="submitting" @click="changeDraft(row.original, 'cancelDraft')">{{ label('cancelDraft') }}</UButton>
            </template>
            <UButton v-if="row.original.status === 'CONFIRMED' && row.original.targetType !== 'WORK_PROCESS' && (!isRework(row.original) || permissions.canWrite('production'))"
              color="success" variant="link" size="xs" :disabled="submitting" @click="openAction(row.original, 'ship')">
              {{ label(isRework(row.original) ? 'shipRework' : 'ship') }}
            </UButton>
            <UButton v-if="row.original.status === 'CONFIRMED' || row.original.status === 'SHIPPED'"
              color="primary" variant="link" size="xs" :disabled="submitting" @click="openAction(row.original, 'close')">{{ label('close') }}</UButton>
            <UButton v-if="row.original.status === 'CONFIRMED'" color="error" variant="link" size="xs" :disabled="submitting"
              @click="openAction(row.original, 'void')">{{ label('void') }}</UButton>
          </div>
        </template>
      </UTable>
      <div v-if="total > 0" class="pager">
        <UPagination :page="page" :items-per-page="size" :total="total" show-edges :sibling-count="1" @update:page="changePage" />
      </div>
    </section>

    <UModal v-model:open="showCreate" :title="label('create')" :description="label('createDescription')"
      :dismissible="!submitting && !findingInspections && !findingTargets" :ui="{ content: 'max-w-[560px]' }">
      <template #body>
        <div class="form-grid">
          <UFormField :label="label('inspectionSearch')" required>
            <div class="field-row">
              <UInput v-model="inspectionKeyword" class="grow" :disabled="findingInspections || findingTargets" @keydown.enter.prevent="findInspections" />
              <UButton :loading="findingInspections" :disabled="!inspectionKeyword.trim() || findingTargets" @click="findInspections">{{ label('search') }}</UButton>
            </div>
          </UFormField>
          <UFormField v-if="inspections.length" :label="label('inspection')" required>
            <USelect :model-value="inspectionId || undefined" :items="inspections.map(row => ({ value: row.id, label: inspectionLabel(row) }))"
              :disabled="findingTargets || submitting" class="w-full" @update:model-value="selectInspection" />
          </UFormField>
          <p v-else-if="searched">{{ label('noInspection') }}</p>
          <UFormField v-if="inspectionId" :label="label('recipient')" required>
            <USelect v-if="findingTargets || sourceOptions.length" v-model="targetKey" :items="sourceOptions" :loading="findingTargets"
              :disabled="findingTargets || submitting" class="w-full" />
            <p v-else>{{ label('noRecipient') }}</p>
          </UFormField>
          <UFormField v-if="target" :label="label('quantity')" required :description="max === undefined ? undefined : label('available', { max, unit: target.unit })">
            <div class="field-row">
              <UInputNumber v-model="quantity" :min="0" :max="max" :step-snapping="false"
                :format-options="{ maximumFractionDigits: 4 }" :disabled="submitting" class="w-48" />
              <span>{{ target.unit }}</span>
            </div>
          </UFormField>
          <UFormField v-if="target" :label="label('reason')">
            <UTextarea v-model="returnReason" :maxlength="500" :rows="2" :disabled="submitting" class="w-full" />
          </UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" :disabled="submitting || findingInspections || findingTargets" @click="showCreate = false">{{ label('cancel') }}</UButton>
        <UButton :disabled="!createValid" :loading="submitting" @click="submitCreate">{{ label('createDraft') }}</UButton>
      </template>
    </UModal>

    <UModal v-model:open="actionOpen" :title="label('actionPrompt', { action: actionName, number: current?.returnNumber })"
      :description="[current?.targetName || current?.targetId, current?.quantity, current?.unit].filter(Boolean).join(' · ')"
      :dismissible="!submitting" :ui="{ content: 'max-w-[460px]' }">
      <template #body>
        <div class="form-grid">
          <UFormField v-if="action === 'ship'" :label="label('tracking')" required>
            <UInput v-model="tracking" :maxlength="128" :disabled="submitting" class="w-full" />
          </UFormField>
          <template v-else>
            <UFormField :label="label(action === 'void' ? 'voidReason' : 'conclusion')" required>
              <USelect v-model="reasonCode" :items="reasonItems" :disabled="submitting" class="w-full" />
            </UFormField>
            <UFormField v-if="reasonCode === 'other'" :label="label('details')" required>
              <UTextarea v-model="detail" :maxlength="500" :rows="3" :disabled="submitting" class="w-full" />
            </UFormField>
          </template>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" :disabled="submitting" @click="actionOpen = false">{{ label('cancel') }}</UButton>
        <UButton :color="action === 'void' ? 'error' : 'primary'" :loading="submitting"
          :disabled="action === 'ship' ? !tracking.trim() : !actionDetail" @click="submitAction">{{ actionName }}</UButton>
      </template>
    </UModal>
  </div>
</template>

<style scoped>
.return-list { padding: var(--cs-space-4); }
.head-main, .head-actions, .filters, .row-actions, .field-row { display: flex; align-items: center; gap: var(--cs-space-3); }
.head-main { flex: 1; min-width: 0; }
.head-icon { flex: none; object-fit: contain; }
.filters, .row-actions { flex-wrap: wrap; }
.filters, .pager { padding: var(--cs-space-4) var(--cs-space-5); }
.pager { display: flex; justify-content: flex-end; }
.form-grid { display: grid; gap: var(--cs-space-3); }
</style>
