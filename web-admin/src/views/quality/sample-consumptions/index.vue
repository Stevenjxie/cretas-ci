<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  closeSample, confirmSample, getSampleConsumptions, getSamplePolicy, saveSamplePolicy, SAMPLE_TYPES,
  type SampleConsumption, type SampleDisposition, type SampleStatus, type SampleType,
} from '@/api/sampleConsumptions';
import { localeNumber } from '@/i18n/format';
import { useT } from '@/i18n-pilot/useT';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { ApiError } from '@/types/api';
import type { CsTableColumn } from '@/types/csTable';
import RegisterSampleModal from './RegisterSampleModal.vue';

const { t } = useI18n();
const label = (key: string, values: Record<string, unknown> = {}) => t(`quality.sampleConsumption.${key}`, values);
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('quality'));
const canConfigure = computed(() => permissionStore.canWrite('system'));

const PAGE_SIZE = 20;
const ALL = '__all__';
const STATUSES: SampleStatus[] = ['REGISTERED', 'DEDUCTED', 'REVERSED', 'CANCELLED'];
const DISPOSITIONS: SampleDisposition[] = ['DESTROYED', 'RETAINED_OUT', 'SENT_OUT'];
const REASONS = ['returned', 'wrongQuantity', 'wrongBatch', 'other'] as const;

const consuming = ref<SampleType[]>([]);
const draft = ref<SampleType[]>([]);
const policyLoaded = ref(false);
const savingPolicy = ref(false);
const rows = ref<SampleConsumption[]>([]);
// 处置提示只随首次冲销返回，列表刷新后仍需保留。
const stockHints = reactive(new Map<number, string>());
const total = ref(0);
const page = ref(1);
const loading = ref(false);
const error = ref('');
const filters = reactive({ type: ALL as SampleType | typeof ALL, status: ALL as SampleStatus | typeof ALL, batchNumber: '' });
let applied: { sampleType?: SampleType; status?: SampleStatus; batchNumber?: string } = {};
let sequence = 0;

const registerOpen = ref(false);
const acting = ref(false);
const confirming = ref<SampleConsumption | null>(null);
const disposition = ref<SampleDisposition>('DESTROYED');
const closing = ref<{ row: SampleConsumption; action: 'reverse' | 'cancel' } | null>(null);
const reason = ref<(typeof REASONS)[number]>('returned');
const reasonText = ref('');

const typeItems = computed(() => [{ label: label('allTypes'), value: ALL },
  ...SAMPLE_TYPES.map(value => ({ label: label(`types.${value}`), value }))]);
const statusItems = computed(() => [{ label: label('allStatuses'), value: ALL },
  ...STATUSES.map(value => ({ label: label(`status.${value}`), value }))]);
const dispositionItems = computed(() => DISPOSITIONS.map(value => ({ label: label(`disposition.${value}`), value })));
const reasonItems = computed(() => REASONS.filter(value => value !== 'returned' || closing.value?.action === 'reverse')
  .map(value => ({ label: label(`reason.${value}`), value })));
const policyChanged = computed(() => draft.value.length !== consuming.value.length
  || draft.value.some(type => !consuming.value.includes(type)));
const confirmOpen = computed({ get: () => confirming.value !== null, set: open => { if (!open) confirming.value = null; } });
const closeOpen = computed({ get: () => closing.value !== null, set: open => { if (!open) closing.value = null; } });

const columns = computed<CsTableColumn<SampleConsumption>[]>(() => [
  { id: 'registeredAt', header: label('time'), accessorFn: row => row.registeredAt.replace('T', ' ').slice(0, 19) },
  { id: 'sampleType', header: label('type'), accessorFn: row => label(`types.${row.sampleType}`) },
  { id: 'stock', header: label('stock') },
  { id: 'quantity', header: label('quantity'), accessorFn: row => `${localeNumber(row.quantity)} ${row.unit}` },
  { id: 'status', header: label('statusTitle') },
  { id: 'actions', header: label('actions') },
]);

function message(e: unknown): string {
  return e instanceof ApiError ? e.message : label('loadError');
}

function summary(row: SampleConsumption): string {
  return label('summary', { item: row.itemName ?? row.stockBatchNumber, batch: row.stockBatchNumber,
    quantity: localeNumber(row.stockQuantity), unit: row.stockUnit });
}

async function loadPolicy() {
  const id = factoryId.value;
  if (!id) return;
  try {
    const result = await getSamplePolicy(id);
    if (!result.success || !result.data) throw new ApiError(result.message || label('loadError'));
    if (id !== factoryId.value) return;
    consuming.value = result.data.consumingTypes;
    draft.value = [...result.data.consumingTypes];
    policyLoaded.value = true;
  } catch (e) {
    error.value = message(e);
  }
}

async function load() {
  const id = factoryId.value;
  if (!id) return;
  const seq = ++sequence;
  loading.value = true;
  error.value = '';
  try {
    const result = await getSampleConsumptions(id, { ...applied, page: page.value, size: PAGE_SIZE });
    if (!result.success || !result.data) throw new ApiError(result.message || label('loadError'));
    if (seq === sequence) {
      rows.value = result.data.content;
      total.value = result.data.totalElements;
    }
  } catch (e) {
    if (seq === sequence) {
      rows.value = [];
      total.value = 0;
      error.value = message(e);
    }
  } finally {
    if (seq === sequence) loading.value = false;
  }
}

function applyFilters() {
  applied = {
    sampleType: filters.type === ALL ? undefined : filters.type,
    status: filters.status === ALL ? undefined : filters.status,
    batchNumber: filters.batchNumber.trim() || undefined,
  };
  page.value = 1;
  void load();
}

function toggle(type: SampleType, on: boolean) {
  draft.value = on ? [...draft.value, type] : draft.value.filter(value => value !== type);
}

async function savePolicy() {
  const id = factoryId.value;
  if (!id || savingPolicy.value) return;
  savingPolicy.value = true;
  try {
    const result = await saveSamplePolicy(id, draft.value);
    if (result.success) await loadPolicy();
    else error.value = result.message || label('saveError');
  } catch (e) {
    error.value = message(e);
  } finally {
    savingPolicy.value = false;
  }
}

/** 写操作失败时拦截器已经把后端原文弹出来了, 这里保留弹窗和输入。 */
async function run<T extends { success: boolean }>(action: () => Promise<T>): Promise<T | undefined> {
  if (acting.value) return;
  acting.value = true;
  try {
    const result = await action();
    if (!result.success) return;
    await load();
    return result;
  } catch {
    return;
  } finally {
    acting.value = false;
  }
}

function openConfirm(row: SampleConsumption) {
  disposition.value = 'DESTROYED';
  confirming.value = row;
}

async function submitConfirm() {
  const row = confirming.value;
  const id = factoryId.value;
  if (row && id && await run(() => confirmSample(id, row.id, disposition.value))) confirming.value = null;
}

function openClose(row: SampleConsumption, action: 'reverse' | 'cancel') {
  reason.value = action === 'reverse' ? 'returned' : 'wrongQuantity';
  reasonText.value = '';
  closing.value = { row, action };
}

async function submitClose() {
  const target = closing.value;
  const id = factoryId.value;
  if (!target || !id) return;
  // 原因要落库: 固定中文, 不随界面语言变
  const text = reason.value === 'other' ? reasonText.value.trim() : useT().zh(`quality.sampleConsumption.reason.${reason.value}`);
  if (!text) return;
  const result = await run(() => closeSample(id, target.row.id, target.action, text));
  if (!result || id !== factoryId.value) return;
  closing.value = null;
  const hint = result.data?.stockActionHint?.trim();
  if (target.action === 'reverse' && hint) stockHints.set(target.row.id, hint);
}

function registered() {
  registerOpen.value = false;
  applyFilters();
}

watch(factoryId, () => {
  ++sequence;
  stockHints.clear();
  policyLoaded.value = false;
  consuming.value = [];
  draft.value = [];
  applyFilters();
  void loadPolicy();
}, { immediate: true });
</script>

<template>
  <div class="space-y-4">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <h1 class="text-xl font-semibold text-highlighted">{{ label('title') }}</h1>
      <UButton v-if="canWrite" size="lg" :disabled="!consuming.length" data-testid="sample-register" @click="registerOpen = true">
        {{ label('register') }}
      </UButton>
    </div>

    <UAlert v-if="policyLoaded && !consuming.length" color="neutral" variant="subtle" :title="label('offTitle')"
      :description="label(canConfigure ? 'offHintAdmin' : 'offHint')" data-testid="sample-off" />

    <section v-if="canConfigure && policyLoaded" class="cs-card p-4" data-testid="sample-policy">
      <h2 class="font-medium text-highlighted">{{ label('policyTitle') }}</h2>
      <p class="mt-1 text-sm text-muted">{{ label('policyHint') }}</p>
      <div class="mt-3 flex flex-wrap gap-x-6 gap-y-3">
        <USwitch v-for="type in SAMPLE_TYPES" :key="type" :model-value="draft.includes(type)"
          :label="label(`types.${type}`)" @update:model-value="(on: boolean) => toggle(type, on)" />
      </div>
      <UButton class="mt-3" :loading="savingPolicy" :disabled="!policyChanged" data-testid="sample-policy-save" @click="savePolicy">
        {{ label('save') }}
      </UButton>
    </section>

    <section class="cs-card">
      <form class="flex flex-wrap items-end gap-3 p-4" :aria-label="label('filters')" @submit.prevent="applyFilters">
        <UFormField :label="label('type')"><USelect v-model="filters.type" :items="typeItems" class="w-40" /></UFormField>
        <UFormField :label="label('statusTitle')"><USelect v-model="filters.status" :items="statusItems" class="w-36" /></UFormField>
        <UFormField :label="label('batch')"><UInput v-model="filters.batchNumber" class="w-44" /></UFormField>
        <UButton type="submit" :loading="loading">{{ label('search') }}</UButton>
      </form>
      <UAlert v-for="[id, hint] in stockHints" :key="id" color="warning" variant="subtle" role="alert"
        :title="label('stockActionTitle')" close class="mx-4 mb-3 w-auto" data-testid="sample-stock-hint"
        @update:open="stockHints.delete(id)">
        <template #description>{{ hint }}</template>
      </UAlert>
      <UAlert v-if="error" color="error" variant="subtle" :title="error" class="mx-4 mb-3"
        :actions="[{ label: label('retry'), onClick: load }]" />
      <UTable :data="rows" :columns="columns" :loading="loading" class="cs-table">
        <template #empty>{{ label('empty') }}</template>
        <template #stock-cell="{ row }">
          <div>{{ row.original.itemName ?? row.original.stockBatchNumber }}</div>
          <div class="text-xs text-muted">{{ label(`stock_${row.original.stockType}`) }} · {{ row.original.stockBatchNumber }}</div>
        </template>
        <template #status-cell="{ row }">
          <UBadge :color="row.original.status === 'DEDUCTED' ? 'warning' : 'neutral'" variant="subtle">
            {{ label(`status.${row.original.status}`) }}
          </UBadge>
          <span v-if="row.original.disposition" class="ml-2 text-xs text-muted">
            {{ label(`disposition.${row.original.disposition}`) }}
          </span>
        </template>
        <template #actions-cell="{ row }">
          <div v-if="canWrite" class="flex flex-wrap gap-2">
            <UButton v-if="row.original.status === 'REGISTERED'" size="lg" :disabled="acting"
              data-testid="sample-confirm" @click="openConfirm(row.original)">{{ label('confirm') }}</UButton>
            <UButton v-if="row.original.status === 'REGISTERED'" size="lg" color="neutral" variant="outline" :disabled="acting"
              data-testid="sample-cancel" @click="openClose(row.original, 'cancel')">{{ label('cancelRecord') }}</UButton>
            <UButton v-if="row.original.status === 'DEDUCTED'" size="lg" color="neutral" variant="outline" :disabled="acting"
              data-testid="sample-reverse" @click="openClose(row.original, 'reverse')">{{ label('reverse') }}</UButton>
          </div>
        </template>
      </UTable>
      <div class="flex flex-wrap items-center justify-between gap-3 border-t border-default px-4 py-3">
        <span class="text-sm text-muted">{{ label('total', { count: total }) }}</span>
        <UPagination v-if="total > PAGE_SIZE" v-model:page="page" :items-per-page="PAGE_SIZE" :total="total" :disabled="loading"
          @update:page="load" />
      </div>
    </section>

    <RegisterSampleModal v-if="factoryId" v-model:open="registerOpen" :factory-id="factoryId" :consuming-types="consuming"
      @registered="registered" />

    <UModal v-model:open="confirmOpen" :title="label('confirm')" :ui="{ footer: 'justify-end' }">
      <template #body>
        <div v-if="confirming" class="space-y-4">
          <p class="font-medium">{{ summary(confirming) }}</p>
          <URadioGroup v-model="disposition" :items="dispositionItems" :legend="label('dispositionTitle')" />
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" size="lg" @click="confirming = null">{{ label('back') }}</UButton>
        <UButton size="lg" :loading="acting" :disabled="acting" data-testid="sample-confirm-submit" @click="submitConfirm">
          {{ label('confirmSubmit') }}
        </UButton>
      </template>
    </UModal>

    <UModal v-model:open="closeOpen" :title="label(closing?.action === 'cancel' ? 'cancelRecord' : 'reverse')"
      :ui="{ footer: 'justify-end' }">
      <template #body>
        <div v-if="closing" class="space-y-4">
          <p class="font-medium">{{ summary(closing.row) }}</p>
          <p v-if="closing.action === 'reverse'" class="text-sm text-muted">{{ label('reverseHint') }}</p>
          <UFormField :label="label('reasonTitle')"><USelect v-model="reason" :items="reasonItems" class="w-full" /></UFormField>
          <UTextarea v-if="reason === 'other'" v-model="reasonText" :maxlength="500" :placeholder="label('reasonPlaceholder')"
            class="w-full" />
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" size="lg" @click="closing = null">{{ label('back') }}</UButton>
        <UButton size="lg" :loading="acting" :disabled="acting || (reason === 'other' && !reasonText.trim())"
          data-testid="sample-close-submit" @click="submitClose">{{ label('submit') }}</UButton>
      </template>
    </UModal>
  </div>
</template>
