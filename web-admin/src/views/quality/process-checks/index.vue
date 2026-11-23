<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  getProcessChecks,
  getProcessCheckProductOptions,
  type ProcessCheckFilters,
  type ProcessCheckResult,
  type ProcessCheckRow,
  type ProcessCheckType,
} from '@/api/processChecks';
import { useT } from '@/i18n-pilot/useT';
import { useAuthStore } from '@/store/modules/auth';
import type { CsTableColumn } from '@/types/csTable';
import { ApiError } from '@/types/api';

const { t } = useT();
const label = (key: string, values?: Record<string, unknown>) => t(`quality.processChecks.${key}`, values);
const authStore = useAuthStore();
const factoryId = computed(() => authStore.factoryId);
const PAGE_SIZE = 20;
const ALL = '__all__';

const filters = reactive({ dateFrom: '', dateTo: '', type: ALL as ProcessCheckType | typeof ALL, productTypeId: ALL, batchNumber: '' });
let applied: ProcessCheckFilters = {};
let sequence = 0;
let productSequence = 0;
const response = ref<ProcessCheckResult | null>(null);
const page = ref(1);
const loading = ref(false);
const error = ref('');
const products = ref<{ label: string; value: string }[]>([]);
const productError = ref('');
const productsLoading = ref(false);
const total = computed(() => response.value?.records.totalElements ?? 0);
const productItems = computed(() => [{ label: label('allProducts'), value: ALL }, ...products.value]);
const typeItems = computed(() => [{ label: label('allTypes'), value: ALL },
  ...(response.value?.typeCounts ?? []).map(({ type }) => ({ label: typeLabel(type), value: type }))]);
const invalidDates = computed(() => Boolean(filters.dateFrom && filters.dateTo && filters.dateFrom > filters.dateTo));

function typeLabel(type: ProcessCheckType): string {
  return label(`types.${type}`);
}

function display(value: string | number | null): string {
  return value == null || value === '' ? label('missing') : String(value);
}

const columns = computed<CsTableColumn<ProcessCheckRow>[]>(() => [
  { id: 'checkedAt', header: label('time'), accessorFn: (row) => row.checkedAt.replace('T', ' ').slice(0, 19) },
  { id: 'batchNumber', header: label('batch'), accessorFn: (row) => display(row.batchNumber) },
  { id: 'productName', header: label('product'), accessorFn: (row) => display(row.productName),
    meta: { class: { td: 'min-w-32 max-w-52 whitespace-normal break-words' } } },
  { id: 'stageName', header: label('stage'), accessorFn: (row) => display(row.stageName) },
  { id: 'type', header: label('type'), accessorFn: (row) => typeLabel(row.type) },
  { id: 'operatorName', header: label('operator'), accessorFn: (row) => display(row.operatorName) },
  { id: 'inputWeight', header: label('inputWeight'), accessorFn: (row) => display(row.inputWeight) },
  { id: 'outputWeight', header: label('outputWeight'), accessorFn: (row) => display(row.outputWeight) },
  { id: 'readings', header: label('readings') },
  { id: 'notes', header: label('notes'), accessorFn: (row) => display(row.notes),
    meta: { class: { td: 'min-w-28 max-w-64 whitespace-normal break-words' } } },
]);

function message(e: unknown, fallbackKey: string): string {
  return e instanceof ApiError ? e.message : label(fallbackKey);
}

async function loadProducts() {
  const id = factoryId.value;
  const seq = ++productSequence;
  productError.value = '';
  products.value = [];
  productsLoading.value = Boolean(id);
  if (!id) return;
  try {
    const result = await getProcessCheckProductOptions(id);
    if (!result.success || !result.data) throw new ApiError(result.message || label('productError'));
    if (seq === productSequence) products.value = result.data.content.map(({ id: value, name }) => ({ label: name, value }));
  } catch (e) {
    if (seq === productSequence) productError.value = message(e, 'productError');
  } finally {
    if (seq === productSequence) productsLoading.value = false;
  }
}

async function load() {
  const id = factoryId.value;
  if (!id) return;
  const seq = ++sequence;
  loading.value = true;
  error.value = '';
  try {
    const result = await getProcessChecks(id, { ...applied, page: page.value, size: PAGE_SIZE });
    if (!result.success || !result.data) throw new ApiError(result.message || label('loadError'));
    if (seq === sequence) response.value = result.data;
  } catch (e) {
    if (seq === sequence) {
      response.value = null;
      error.value = message(e, 'loadError');
    }
  } finally {
    if (seq === sequence) loading.value = false;
  }
}

function applyFilters() {
  if (invalidDates.value) return;
  applied = {
    dateFrom: filters.dateFrom || undefined,
    dateTo: filters.dateTo || undefined,
    type: filters.type === ALL ? undefined : filters.type,
    productTypeId: filters.productTypeId === ALL ? undefined : filters.productTypeId,
    batchNumber: filters.batchNumber.trim() || undefined,
  };
  page.value = 1;
  void load();
}

function resetFilters() {
  Object.assign(filters, { dateFrom: '', dateTo: '', type: ALL, productTypeId: ALL, batchNumber: '' });
  applyFilters();
}

watch(factoryId, () => {
  ++sequence;
  loading.value = false;
  error.value = '';
  response.value = null;
  resetFilters();
  void loadProducts();
}, { immediate: true });
</script>

<template>
  <div class="space-y-4">
    <h1 class="text-xl font-semibold text-highlighted">{{ label('title') }}</h1>

    <div v-if="response" class="grid grid-cols-2 gap-3 md:grid-cols-4" :aria-label="label('summary')">
      <UCard v-for="item in response.typeCounts" :key="item.type" :ui="{ body: 'p-3 sm:p-4' }">
        <p class="text-sm text-muted">{{ typeLabel(item.type) }}</p>
        <p class="mt-1 text-2xl font-semibold tabular-nums">{{ item.count }}</p>
      </UCard>
    </div>

    <section class="cs-card">
      <form class="flex flex-wrap items-end gap-3 p-4" :aria-label="label('filters')" @submit.prevent="applyFilters">
        <UFormField :label="label('dateFrom')">
          <UInput v-model="filters.dateFrom" type="date" :max="filters.dateTo || undefined" />
        </UFormField>
        <UFormField :label="label('dateTo')">
          <UInput v-model="filters.dateTo" type="date" :min="filters.dateFrom || undefined" />
        </UFormField>
        <UFormField :label="label('type')">
          <USelect v-model="filters.type" :items="typeItems" class="w-36" />
        </UFormField>
        <UFormField :label="label('product')">
          <USelectMenu v-model="filters.productTypeId" :items="productItems" value-key="value" :aria-label="label('product')"
            :search-input="{ placeholder: label('findProduct') }" :loading="productsLoading" class="w-48">
            <template #empty>{{ label('noProducts') }}</template>
          </USelectMenu>
        </UFormField>
        <UFormField :label="label('batch')">
          <UInput v-model="filters.batchNumber" :placeholder="label('batchPlaceholder')" class="w-44" />
        </UFormField>
        <UButton type="submit" :loading="loading" :disabled="invalidDates">{{ label('search') }}</UButton>
        <UButton type="button" color="neutral" variant="outline" @click="resetFilters">{{ label('reset') }}</UButton>
      </form>

      <UAlert v-if="invalidDates" color="warning" variant="subtle" :title="label('invalidDates')" class="mx-4 mb-3" />
      <UAlert v-if="productError" color="warning" variant="subtle" :title="productError" class="mx-4 mb-3"
        :actions="[{ label: label('retry'), onClick: loadProducts }]" />
      <UAlert v-if="error" color="error" variant="subtle" :title="error" class="mx-4 mb-3"
        :actions="[{ label: label('retry'), onClick: load }]" />

      <UTable v-else :data="response?.records.content ?? []" :columns="columns" :loading="loading" class="cs-table">
        <template #empty>{{ loading ? label('loading') : label('empty') }}</template>
        <template #readings-cell="{ row }">
          <div v-if="row.original.passCount != null">{{ label('passCount', { count: row.original.passCount }) }}</div>
          <div v-if="row.original.failCount != null">{{ label('failCount', { count: row.original.failCount }) }}</div>
          <div v-if="row.original.productTemperature != null">
            {{ label('temperature', { value: row.original.productTemperature }) }}
          </div>
          <span v-if="row.original.passCount == null && row.original.failCount == null && row.original.productTemperature == null">
            {{ label('missing') }}
          </span>
        </template>
      </UTable>

      <div v-if="response" class="flex flex-wrap items-center justify-between gap-3 border-t border-default px-4 py-3">
        <span class="text-sm text-muted">{{ label('total', { count: total }) }}</span>
        <UPagination v-if="total > PAGE_SIZE" v-model:page="page" :items-per-page="PAGE_SIZE" :total="total"
          :disabled="loading" :aria-label="label('pagination')" @update:page="load" />
      </div>
    </section>
  </div>
</template>
