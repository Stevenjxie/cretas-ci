<template>
  <CompatDialog
    v-model="visible"
    :title="t('production.batches_supplementalcostsdialog.title_bab3c6a06a93')"
    width="480px"
    :close-on-click-modal="false"
    :close-on-press-escape="!saving"
    :show-close="!saving"
    :before-close="closeWhenIdle"
    destroy-on-close
  >
    <div class="cost-context">
      <strong>{{ t('production.batches_supplementalcostsdialog.text_e7d8ffa5bae4') }}{{ batchNumber || productionPlanId }}</strong><br>
      {{ t('production.batches_supplementalcostsdialog.text_ecb437fc8538') }}
      <p>{{ t('production.batches_supplementalcostsdialog.text_89d9aa8cf3b6') }}</p>
    </div>

    <CompatAlert v-if="savedParamsKey !== null && !saving" type="warning" :closable="false" show-icon
      :title="costsSaved ? t('production.batches_supplementalcostsdialog.title_087c994cac65') : t('production.batches_supplementalcostsdialog.title_fb3f6030e87f')"
      class="dialog-error" />

    <CompatAlert
      v-if="errorMessage"
      :title="errorMessage"
      type="error"
      :closable="false"
      show-icon
      class="dialog-error"
    />

    <CompatForm label-width="110px" @submit.prevent="submit">
      <CompatFormItem :label="t('production.batches_supplementalcostsdialog.label_8334d00ff0c7')">
        <CompatInput data-testid="supplemental-equipment-cost"
          v-model="equipmentInput"
          :disabled="saving"
          type="number"
          min="0"
          step="0.01"
          inputmode="decimal"
          :placeholder="t('production.batches_supplementalcostsdialog.placeholder_a4de4ac23621')"
        >
          <template #append>{{ t('production.batches_supplementalcostsdialog.text_7f77f23af7b0') }}</template>
        </CompatInput>
      </CompatFormItem>
      <CompatFormItem :label="t('production.batches_supplementalcostsdialog.label_d91321cafd0f')">
        <CompatInput data-testid="supplemental-other-cost"
          v-model="otherInput"
          :disabled="saving"
          type="number"
          min="0"
          step="0.01"
          inputmode="decimal"
          :placeholder="t('production.batches_supplementalcostsdialog.placeholder_a4de4ac23621')"
        >
          <template #append>{{ t('production.batches_supplementalcostsdialog.text_7f77f23af7b0') }}</template>
        </CompatInput>
      </CompatFormItem>
    </CompatForm>

    <template #footer>
      <UButton color="neutral" variant="outline" :disabled="saving" @click="visible = false">{{ savedParamsKey !== null ? t('production.batches_supplementalcostsdialog.text_f8b3d208dbaa') : t('production.batches_supplementalcostsdialog.text_2cd0f3be8738') }}</UButton>
      <UButton data-testid="supplemental-costs-submit" color="primary" :loading="saving" @click="submit">
        {{ costsSaved ? t('production.batches_supplementalcostsdialog.text_27f676f81a5e') : t('production.batches_supplementalcostsdialog.text_9d962557f2d3') }}
      </UButton>
    </template>
  </CompatDialog>
</template>

<script setup lang="ts">
import { CompatAlert, CompatInput, CompatDialog, CompatForm, CompatFormItem } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { put } from '@/api/request';
import { recalculateSettledPlanCosts } from '@/api/productionPlan';

interface Props {
  modelValue: boolean;
  factoryId: string;
  productionPlanId: string;
  batchNumber?: string;
  contextKey?: string;
  equipmentCost?: number | null;
  otherCost?: number | null;
}

const props = defineProps<Props>();
const emit = defineEmits<{
  (event: 'update:modelValue', value: boolean): void;
  (event: 'saved'): void;
  (event: 'costs-updated'): void;
}>();

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => {
    // A failed recalculation does not undo the separate, successful save.
    if (!value && savedParamsKey.value !== null) emit('costs-updated');
    emit('update:modelValue', value);
  },
});

const equipmentInput = ref('');
const otherInput = ref('');
const saving = ref(false);
const errorMessage = ref('');
const savedParamsKey = ref<string | null>(null);
const costsSaved = computed(() => savedParamsKey.value !== null && savedParamsKey.value === paramsKey());
const identity = () => JSON.stringify([props.factoryId, props.productionPlanId, props.contextKey]);
let generation = 0;
let disposed = false;

function inputValue(value: number | null | undefined): string {
  return value == null ? '' : String(value);
}

function resetForm(): void {
  equipmentInput.value = inputValue(props.equipmentCost);
  otherInput.value = inputValue(props.otherCost);
  errorMessage.value = '';
  savedParamsKey.value = null;
}

watch(() => [props.modelValue, identity()] as const, ([opened, current], previous) => {
  ++generation;
  if (previous && current !== previous[1] && opened) emit('update:modelValue', false);
  if (opened) resetForm();
}, { immediate: true, flush: 'sync' });
onBeforeUnmount(() => { disposed = true; ++generation; });

function closeWhenIdle(done: () => void): void {
  if (!saving.value) done();
}

function parseAmount(value: string): number | null {
  const trimmed = value.trim();
  if (!trimmed) return null;
  const amount = Number(trimmed);
  return Number.isFinite(amount) && amount >= 0 ? amount : NaN;
}

function paramsKey(): string {
  return JSON.stringify([parseAmount(equipmentInput.value), parseAmount(otherInput.value)]);
}

async function submit(): Promise<void> {
  if (saving.value || disposed || !props.modelValue || !props.factoryId || !props.productionPlanId) return;
  const requestGeneration = generation;
  const requestIdentity = identity();
  const { factoryId, productionPlanId } = props;
  const isCurrent = () => !disposed && props.modelValue && requestGeneration === generation && requestIdentity === identity();
  errorMessage.value = '';
  saving.value = true;
  let stage: 'save' | 'recalculate' = 'save';
  try {
    const equipment = parseAmount(equipmentInput.value);
    const other = parseAmount(otherInput.value);
    if (Number.isNaN(equipment) || Number.isNaN(other)) {
      errorMessage.value = t('production.batches_supplementalcostsdialog.text_d4df523b5171');
      return;
    }
    if (equipment == null && other == null) {
      errorMessage.value = t('production.batches_supplementalcostsdialog.text_31df620f337d');
      return;
    }
    const params: Record<string, number> = {};
    if (equipment != null) params.equipmentCost = equipment;
    if (other != null) params.otherCost = other;
    if (!costsSaved.value) {
      const submittedKey = paramsKey();
      const response = await put<{ settledCostsRecalculated?: boolean }>(
        `/${factoryId}/production-plans/${encodeURIComponent(productionPlanId)}/costs`,
        undefined,
        { params },
      );
      if (!isCurrent()) return;
      if (!response.success) {
        errorMessage.value = response.message || t('production.batches_supplementalcostsdialog.text_13c175d0f415');
        return;
      }
      if (response.data?.settledCostsRecalculated === true) {
        savedParamsKey.value = null;
        emit('saved');
        visible.value = false;
        return;
      }
      savedParamsKey.value = submittedKey;
    }

    stage = 'recalculate';
    const recalculation = await recalculateSettledPlanCosts(factoryId, productionPlanId);
    if (!isCurrent()) return;
    if (!recalculation.success || !recalculation.data) {
      errorMessage.value = t('production.batches_supplementalcostsdialog.text_eb0b719a3578', [recalculation.message || t('production.batches_supplementalcostsdialog.text_517137cb13a2')]);
      return;
    }

    savedParamsKey.value = null;
    emit('saved');
    visible.value = false;
  } catch (error: unknown) {
    if (!isCurrent()) return;
    const failure = error as {
      message?: string;
      response?: { data?: { message?: string } };
    };
    const message = failure.response?.data?.message || failure.message || t('production.batches_supplementalcostsdialog.text_7f361b6e895f');
    errorMessage.value = stage === 'recalculate'
      ? t('production.batches_supplementalcostsdialog.text_eb0b719a3578', [message])
      : `${savedParamsKey.value !== null ? t('production.batches_supplementalcostsdialog.text_03611b197416') : t('production.batches_supplementalcostsdialog.text_13c175d0f415')}：${message}`;
  } finally {
    saving.value = false;
  }
}
</script>

<style scoped>
.cost-context {
  margin-bottom: 16px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
  line-height: 1.6;
}

.dialog-error {
  margin-bottom: 16px;
}
</style>
