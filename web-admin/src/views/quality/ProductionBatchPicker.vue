<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue';
import { get } from '@/api/request';
import { useT } from '@/i18n-pilot/useT';

interface Batch {
  id: number | string;
  batchNumber: string;
  productName?: string;
  batchType?: string;
}
interface BatchPage { content: Batch[]; totalPages: number }
interface Option { value: string; label: string }

const props = defineProps<{ factoryId?: string | null; disabled?: boolean }>();
const model = defineModel<string>();
const { t } = useT();
const term = ref('');
const options = ref<Option[]>([]);
const selected = ref<Option>();
const loading = ref(false);
const error = ref('');
const more = ref(false);
const empty = ref(false);
let page = 0;
let generation = 0;
let timer: ReturnType<typeof setTimeout> | undefined;

function invalidate() {
  clearTimeout(timer);
  generation++;
}
onBeforeUnmount(invalidate);

async function load() {
  const factory = props.factoryId;
  if (!factory) return;
  const request = ++generation;
  loading.value = true;
  error.value = '';
  try {
    // Only the WIP-inclusive list binds batchNumber. Keep synthetic clerk rows
    // out of quality workflows, advancing past pages made up entirely of WIP.
    const batchNumber = term.value.trim();
    do {
      const response = await get<BatchPage>(`/${factory}/processing/batches-with-clerk-wip`, {
        params: { page: page + 1, size: 30, ...(batchNumber ? { batchNumber } : {}) },
      });
      if (request !== generation) return;
      if (!response.success || !Array.isArray(response.data?.content) || !Number.isInteger(response.data.totalPages)) {
        throw new Error(response.message || t('quality.inspections_list.message_5c05bb94dc40'));
      }
      page++;
      more.value = page < response.data.totalPages;
      const rows = response.data.content.filter(row => row.batchType !== 'CLERK_WIP');
      for (const row of rows) {
        const value = String(row.id);
        if (!options.value.some(option => option.value === value)) {
          options.value.push({ value, label: [row.batchNumber || value, row.productName].filter(Boolean).join(' · ') });
        }
      }
      if (rows.length) break;
    } while (more.value);
    empty.value = !batchNumber && !options.value.length && !more.value;
  } catch (cause) {
    if (request === generation) error.value = cause instanceof Error ? cause.message : t('quality.inspections_list.message_5c05bb94dc40');
  } finally {
    if (request === generation) loading.value = false;
  }
}

watch([() => props.factoryId, term], ([factory], previous) => {
  invalidate();
  options.value = [];
  page = 0;
  error.value = '';
  empty.value = more.value = false;
  loading.value = Boolean(factory);
  if (factory !== previous?.[0]) {
    selected.value = undefined;
    void load();
  } else if (factory) {
    timer = setTimeout(load, 300);
  }
}, { immediate: true, flush: 'sync' });

function select(value: string) {
  selected.value = options.value.find(item => item.value === value);
  model.value = value;
}
</script>

<template>
  <div data-testid="quality-batch-picker">
    <USelectMenu class="w-full" :model-value="model" value-key="value" :items="options"
      v-model:search-term="term" ignore-filter :loading="loading" :disabled="disabled"
      :placeholder="t('quality.recall.searchBatch')" :search-input="{ placeholder: t('quality.recall.searchBatch') }"
      @update:model-value="select">
      <template v-if="selected && selected.value === model" #default>{{ selected.label }}</template>
      <template v-if="loading || error" #empty>{{ error || t('common.status.loading') }}</template>
      <template #content-bottom>
        <button v-if="more || error" type="button" class="w-full p-2 text-primary" :disabled="loading"
          @mousedown.prevent @click="load">{{ t(error ? 'quality.batchPicker.retry' : 'quality.batchPicker.more') }}</button>
      </template>
    </USelectMenu>
    <div v-if="error" role="alert" class="text-error">{{ error }}</div>
    <slot v-if="empty" name="empty" />
  </div>
</template>
