<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { getProcessChecks, type ProcessCheckType } from '@/api/processChecks';
import {
  getSampleCandidates, registerSample, type SampleCandidates, type SampleDisposition, type SampleType,
} from '@/api/sampleConsumptions';
import { localeNumber } from '@/i18n/format';
import { ApiError } from '@/types/api';

const props = defineProps<{ factoryId: string; consumingTypes: SampleType[] }>();
const emit = defineEmits<{ registered: [] }>();
const open = defineModel<boolean>('open', { required: true });

const { t } = useI18n();
const label = (key: string, values: Record<string, unknown> = {}) => t(`quality.sampleConsumption.${key}`, values);

const STAGE_TYPES: readonly SampleType[] = ['INSPECTION', 'QUALITY_CHECK', 'METAL_DETECTION', 'WEIGHT_CHECK'];
const LATER = '__later__';
const MASS = ['kg', 'g'];

const sampleType = ref<SampleType>();
const batchNumber = ref('');
const records = ref<{ label: string; value: string }[]>([]);
const recordId = ref('');
const sources = ref<SampleCandidates | null>(null);
const sourceKey = ref('');
const quantity = ref<number | null>(null);
const unit = ref('');
const disposition = ref<SampleDisposition | typeof LATER>('DESTROYED');
const requestId = ref('');
const loading = ref(false);
const submitting = ref(false);
const error = ref('');
let sequence = 0;

const typeItems = computed(() => props.consumingTypes.map(value => ({ label: label(`types.${value}`), value })));
const isStage = computed(() => sampleType.value !== undefined && STAGE_TYPES.includes(sampleType.value));
/** 半成品按「已放行 / 每笔待检」拆开列, 选一条就定了取自哪一部分。 */
const options = computed(() => (sources.value?.candidates ?? []).flatMap(candidate => {
  const portions = candidate.portions.length ? candidate.portions
    : [{ stockPortion: undefined, holdLotId: null, available: candidate.available }];
  return portions.map(portion => ({
    value: [candidate.stockType, candidate.stockId, portion.stockPortion ?? '', portion.holdLotId ?? ''].join('|'),
    candidate,
    portion,
    label: label('sourceOption', {
      form: label(`form.${candidate.form}`), item: candidate.itemName ?? '', batch: candidate.batchNumber,
      portion: portion.stockPortion ? label(`portion.${portion.stockPortion}`, { lot: portion.holdLotId ?? '' }) : '',
      available: localeNumber(portion.available), unit: candidate.unit,
    }),
  }));
}));
const selected = computed(() => options.value.find(option => option.value === sourceKey.value));
const unitItems = computed(() => {
  const own = selected.value?.candidate.unit;
  return own && MASS.includes(own) ? MASS : own ? [own] : [];
});
/** 按选的单位换出的可取上限 (只有 kg/g 能换)。 */
const max = computed(() => {
  const option = selected.value;
  if (!option) return 0;
  const own = option.candidate.unit;
  const factor = own === unit.value ? 1 : own === 'kg' ? 1000 : 0.001;
  return Number((option.portion.available * factor).toPrecision(12));
});
const tooMuch = computed(() => quantity.value != null && quantity.value > max.value);
const ready = computed(() => Boolean(selected.value && unit.value && quantity.value && quantity.value > 0) && !tooMuch.value);
const dispositionItems = computed(() => [
  ...(['DESTROYED', 'RETAINED_OUT', 'SENT_OUT'] as const).map(value => ({ label: label(`disposition.${value}`), value })),
  { label: label('later'), value: LATER },
]);

function reset() {
  ++sequence;
  // 一次填写一个标识: 网络重试用同一个, 服务端只认一次
  requestId.value = crypto.randomUUID();
  sampleType.value = props.consumingTypes[0];
  batchNumber.value = '';
  clearRecord();
}

function clearRecord() {
  records.value = [];
  recordId.value = '';
  clearSource();
}

function clearSource() {
  sources.value = null;
  sourceKey.value = '';
  quantity.value = null;
  unit.value = '';
  error.value = '';
}

async function guarded(action: () => Promise<void>) {
  loading.value = true;
  error.value = '';
  try {
    await action();
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : label('loadError');
  } finally {
    loading.value = false;
  }
}

function findRecords() {
  const type = sampleType.value;
  if (!type || !isStage.value) return;
  const seq = ++sequence;
  void guarded(async () => {
    const result = await getProcessChecks(props.factoryId, {
      type: type as ProcessCheckType, batchNumber: batchNumber.value.trim() || undefined, page: 1, size: 50,
    });
    if (!result.success || !result.data) throw new ApiError(result.message || label('loadError'));
    if (seq !== sequence) return;
    clearRecord();
    records.value = result.data.records.content.map(row => ({
      value: String(row.id),
      label: `${row.checkedAt.replace('T', ' ').slice(0, 16)} · ${row.batchNumber} · ${row.productName ?? ''}`,
    }));
    if (!records.value.length) error.value = label('noRecords');
  });
}

function loadSources() {
  const type = sampleType.value;
  const record = recordId.value.trim();
  if (!type || !record) return;
  const seq = ++sequence;
  void guarded(async () => {
    const result = await getSampleCandidates(props.factoryId, type, record);
    if (!result.success || !result.data) throw new ApiError(result.message || label('loadError'));
    if (seq !== sequence) return;
    clearSource();
    sources.value = result.data;
    if (!result.data.candidates.length) error.value = label('noSources');
  });
}

async function submit() {
  const option = selected.value;
  if (!ready.value || !option || !sampleType.value || submitting.value) return;
  submitting.value = true;
  try {
    const result = await registerSample(props.factoryId, {
      requestId: requestId.value,
      sampleType: sampleType.value,
      sourceRecordId: recordId.value.trim(),
      stockType: option.candidate.stockType,
      stockId: option.candidate.stockId,
      stockPortion: option.portion.stockPortion,
      holdLotId: option.portion.holdLotId ?? undefined,
      quantity: quantity.value as number,
      unit: unit.value,
      disposition: disposition.value === LATER ? undefined : disposition.value,
    });
    if (result.success) emit('registered');
  } catch {
    // 拦截器已弹出后端原文; 保留输入让人改数量或换批次
  } finally {
    submitting.value = false;
  }
}

watch(open, value => { if (value) reset(); }, { immediate: true });
watch(sampleType, () => { ++sequence; clearRecord(); });
watch(recordId, () => { clearSource(); if (isStage.value) loadSources(); });
watch(sourceKey, () => {
  unit.value = selected.value?.candidate.unit ?? '';
  quantity.value = null;
});
</script>

<template>
  <UModal v-model:open="open" :title="label('register')" :ui="{ content: 'max-w-xl', footer: 'justify-end' }">
    <template #body>
      <div class="space-y-4">
        <UFormField :label="label('type')"><USelect v-model="sampleType" :items="typeItems" class="w-full" /></UFormField>

        <template v-if="isStage">
          <form class="flex flex-wrap items-end gap-3" @submit.prevent="findRecords">
            <UFormField :label="label('productionBatch')" class="grow"><UInput v-model="batchNumber" class="w-full" /></UFormField>
            <UButton type="submit" size="lg" color="neutral" variant="outline" :loading="loading" data-testid="sample-find">
              {{ label('findRecords') }}
            </UButton>
          </form>
          <UFormField v-if="records.length" :label="label('record')">
            <USelect v-model="recordId" :items="records" class="w-full" />
          </UFormField>
        </template>
        <form v-else class="flex flex-wrap items-end gap-3" @submit.prevent="loadSources">
          <UFormField :label="label('recordNumber')" class="grow"><UInput v-model="recordId" class="w-full" /></UFormField>
          <UButton type="submit" size="lg" color="neutral" variant="outline" :loading="loading" data-testid="sample-load-sources">
            {{ label('loadSources') }}
          </UButton>
        </form>

        <UAlert v-if="error" color="warning" variant="subtle" :title="error" data-testid="sample-error" />

        <template v-if="options.length">
          <UFormField :label="label('source')">
            <URadioGroup v-model="sourceKey" :items="options.map(({ label: text, value }) => ({ label: text, value }))" />
          </UFormField>
          <div v-if="selected" class="space-y-4">
            <div class="flex flex-wrap items-end gap-3">
              <UFormField :label="label('takenQuantity')" :help="label('limit', { max: localeNumber(max), unit })"
                :error="tooMuch ? label('tooMuch', { max: localeNumber(max), unit }) : undefined">
                <UInputNumber v-model="quantity" :min="0" :max="max" :step-snapping="false" :increment="false" :decrement="false"
                  size="lg" class="w-40" data-testid="sample-quantity" />
              </UFormField>
              <UFormField :label="label('unit')"><USelect v-model="unit" :items="unitItems" class="w-24" /></UFormField>
            </div>
            <URadioGroup v-model="disposition" :items="dispositionItems" :legend="label('dispositionTitle')" />
            <UAlert v-if="ready" color="neutral" variant="subtle" data-testid="sample-preview"
              :title="label(disposition === LATER ? 'previewLater' : 'preview', { quantity: localeNumber(quantity ?? 0), unit,
                item: selected.candidate.itemName ?? selected.candidate.batchNumber, batch: selected.candidate.batchNumber })" />
          </div>
        </template>
      </div>
    </template>
    <template #footer>
      <UButton color="neutral" variant="outline" size="lg" @click="open = false">{{ label('back') }}</UButton>
      <UButton size="lg" :loading="submitting" :disabled="!ready || submitting" data-testid="sample-submit" @click="submit">
        {{ label('submit') }}
      </UButton>
    </template>
  </UModal>
</template>
