<script setup lang="ts">
import { CompatAlert, CompatForm, CompatFormItem, CompatInput, CompatOption, CompatRadioButton, CompatRadioGroup, CompatSelect } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { computed, ref, watch } from 'vue';

import { get, post } from '@/api/request';
import {
  buildDynamicAnswers,
  formatDynamicItemStandard,
  isDynamicFormForBatch,
  isNumericValueType,
  itemIsOutOfRange,
  outOfRangeDynamicItems,
  requiredDynamicItems,
  type DynamicQualityForm,
  type DynamicQualitySubmitResponse,
} from './dynamicQualityInspection';

const props = defineProps<{
  factoryId: string;
  batchId: string;
  batchNumber?: string;
  productName?: string;
  form: DynamicQualityForm;
  stageSelection?: {
    inspectionStage: 'IN_PROCESS';
    inspectionObjectType: 'PRODUCTION_BATCH';
    inspectionObjectId: string;
  };
}>();

const emit = defineEmits<{
  submitted: [response: DynamicQualitySubmitResponse];
  cancel: [];
}>();

const values = ref<Record<string, string>>({});
const currentForm = ref<DynamicQualityForm>(props.form);
const notes = ref('');
const sampleUnit = ref('个');
const submitting = ref(false);
const error = ref('');
const stale = ref(false);
const revision = ref(props.form.standardRevision);
const submitGuard = ref(false);
const refreshGuard = ref(false);
const requiredItems = computed(() => requiredDynamicItems(currentForm.value, values.value));
const outOfRangeItems = computed(() => outOfRangeDynamicItems(currentForm.value, values.value));

watch(() => props.form, (next) => {
  currentForm.value = next;
  revision.value = next.standardRevision;
}, { deep: true });

function messageFromError(errorValue: unknown, fallback: string): string {
  if (errorValue instanceof Error && errorValue.message) return errorValue.message;
  if (typeof errorValue === 'object' && errorValue !== null) {
    const response = (errorValue as { response?: { data?: { message?: string } } }).response;
    if (response?.data?.message) return response.data.message;
  }
  return fallback;
}

function isStaleError(errorValue: unknown, message: string): boolean {
  if (typeof errorValue === 'object' && errorValue !== null) {
    const candidate = errorValue as {
      code?: unknown;
      status?: unknown;
      response?: { status?: unknown; data?: { code?: unknown; errorCode?: unknown } };
    };
    const errorCode = candidate.code ?? candidate.response?.data?.errorCode;
    if (errorCode === 'QUALITY_STANDARD_STALE') return true;
    const status = candidate.status ?? candidate.response?.status;
    const responseCode = candidate.response?.data?.code;
    if ((status === 409 || responseCode === 409) && message.includes('质检项目已更新')) return true;
  }
  return message.includes('标准已更新') || message.includes('标准版本') || message.includes('质检项目已更新');
}

function setValue(bindingId: string, value: string | number | undefined): void {
  values.value[bindingId] = value == null ? '' : String(value);
}

async function submit(): Promise<void> {
  if (submitGuard.value) return;
  if (!isDynamicFormForBatch(currentForm.value, props.batchId)) {
    error.value = '当前批次的质检标准已失效，请关闭后重新打开';
    return;
  }
  if (requiredItems.value.length > 0) {
    error.value = `请填写必检项目：${requiredItems.value.map((item) => item.label).join('、')}`;
    return;
  }
  submitGuard.value = true;
  submitting.value = true;
  error.value = '';
  stale.value = false;
  try {
    const response = await post<DynamicQualitySubmitResponse>(
      `/${props.factoryId}/processing/batches/${encodeURIComponent(props.batchId)}/quality-inspections`,
      {
        standardRevision: revision.value,
        sampleSize: 1,
        sampleUnit: sampleUnit.value,
        answers: buildDynamicAnswers(currentForm.value, values.value),
        notes: notes.value || undefined,
        ...props.stageSelection,
      },
    );
    if (!response.success || response.data?.inspection?.id == null) {
      throw new Error(response.message || '服务端未返回完整的质检结果，请保留当前填写内容后重试');
    }
    emit('submitted', response.data);
  } catch (errorValue) {
    const message = messageFromError(errorValue, '提交失败，请检查标准版本后重试');
    stale.value = isStaleError(errorValue, message);
    error.value = message;
    ElMessage.error(message);
  } finally {
    submitGuard.value = false;
    submitting.value = false;
  }
}

async function refreshStandard(): Promise<void> {
  if (refreshGuard.value) return;
  refreshGuard.value = true;
  try {
    const response = await get<DynamicQualityForm>(
      `/${props.factoryId}/processing/batches/${encodeURIComponent(props.batchId)}/quality-form`,
    );
    if (!response.success || !response.data || !isDynamicFormForBatch(response.data, props.batchId)) {
      throw new Error(response.message || '当前批次质检标准读取失败，请重试');
    }
    currentForm.value = response.data;
    revision.value = response.data.standardRevision;
    error.value = '';
    stale.value = false;
  } catch (errorValue) {
    const message = messageFromError(errorValue, '刷新标准失败，当前填写内容已保留');
    error.value = message;
    ElMessage.error(message);
  } finally {
    refreshGuard.value = false;
  }
}
</script>

<template>
  <div class="dynamic-quality-form">
    <CompatAlert
      :title="t('quality.inspections_dynamicqualityinspectionform.title_a15f2d16cdc5')"
      type="info"
      :closable="false"
      show-icon
    >
      <template #default>
        <span>{{ props.productName || currentForm.productName || t('quality.inspections_dynamicqualityinspectionform.text_f75073262b7f') }} · {{ props.batchNumber || props.batchId }}</span>
        <span class="dynamic-hint">{{ t('quality.inspections_dynamicqualityinspectionform.text_ba9fe9ae0d59') }}</span>
      </template>
    </CompatAlert>
    <div class="sample-size-note">
      {{ t('quality.inspections_dynamicqualityinspectionform.text_a83d4426824e') }}
      <CompatSelect v-model="sampleUnit" data-testid="dynamic-inspection-sample-unit" class="sample-unit-select">
        <CompatOption v-for="unit in ['个', '件', 'kg', 'g', 't', 'L', 'mL']" :key="unit" :value="unit" :label="unit" />
      </CompatSelect>
    </div>

    <CompatForm label-position="top" class="dynamic-fields" @submit.prevent="submit">
      <CompatFormItem
        v-for="(item, index) in currentForm.items"
        :key="item.bindingId"
        :label="`${index + 1}. ${item.label}${item.effectiveIsRequired ? '（必检）' : ''}`"
        :required="item.effectiveIsRequired === true"
      >
        <div class="dynamic-field-meta">
          <span v-if="formatDynamicItemStandard(item)">{{ formatDynamicItemStandard(item) }}</span>
          <span v-else>{{ item.unit || t('quality.inspections_dynamicqualityinspectionform.text_3be9bf13138e') }}</span>
          <span v-if="item.effectiveStandardValue">{{ t('quality.inspections_dynamicqualityinspectionform.text_6bea77acefb3') }} {{ item.effectiveStandardValue }}</span>
        </div>
        <CompatRadioGroup
          v-if="item.valueType === 'BOOLEAN'"
          :model-value="values[item.bindingId]"
          @update:model-value="setValue(item.bindingId, String($event))"
        >
          <CompatRadioButton label="true">{{ t('quality.inspections_dynamicqualityinspectionform.text_b5141d3d19e9') }}</CompatRadioButton>
          <CompatRadioButton label="false">{{ t('quality.inspections_dynamicqualityinspectionform.text_0c70665b6eb6') }}</CompatRadioButton>
        </CompatRadioGroup>
        <CompatInput
          v-else
          :model-value="values[item.bindingId] || ''"
          :type="isNumericValueType(item.valueType) ? 'number' : 'text'"
          :placeholder="isNumericValueType(item.valueType) ? t('quality.inspections_dynamicqualityinspectionform.placeholder_b67a0f7f461e') : t('quality.inspections_dynamicqualityinspectionform.placeholder_49937a1d7e72')"
          clearable
          @update:model-value="setValue(item.bindingId, $event)"
        />
        <div v-if="itemIsOutOfRange(item, values[item.bindingId])" class="range-warning">
          {{ t('quality.inspections_dynamicqualityinspectionform.text_a1d91232f67a') }}
        </div>
      </CompatFormItem>

      <CompatFormItem :label="t('quality.inspections_dynamicqualityinspectionform.label_daede9881787')">
        <CompatInput v-model="notes" type="textarea" :rows="2" :placeholder="t('quality.inspections_dynamicqualityinspectionform.placeholder_b405227c7e3f')" />
      </CompatFormItem>
    </CompatForm>

    <CompatAlert v-if="requiredItems.length" :title="`还有 ${requiredItems.length} 项必检内容未填写`" type="warning" :closable="false" />
    <CompatAlert v-if="outOfRangeItems.length" :title="t('quality.inspections_dynamicqualityinspectionform.title_52de46c1c3ec')" type="warning" :closable="false" />
    <CompatAlert v-if="error" :title="error" type="error" :closable="false" show-icon />

    <div class="dynamic-actions">
      <UButton color="neutral" variant="outline" @click="emit('cancel')">{{ t('quality.inspections_dynamicqualityinspectionform.action_2cd0f3be8738') }}</UButton>
      <UButton v-if="stale" color="warning" @click="refreshStandard">{{ t('quality.inspections_dynamicqualityinspectionform.action_ace6a00c15c7') }}</UButton>
      <UButton color="primary" :loading="submitting" :disabled="submitting" @click="submit">{{ t('quality.inspections_dynamicqualityinspectionform.action_44895e0efaeb') }}</UButton>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.dynamic-quality-form { padding: 4px 0; }
.dynamic-hint { display: block; margin-top: 6px; color: var(--text-color-secondary, #606266); }
.sample-size-note { margin-top: 12px; padding: 8px 12px; color: var(--text-color-primary, #303133); background: var(--el-color-info-light-9); border-radius: 4px; font-size: 13px; }
.sample-unit-select { width: 100px; margin-left: 8px; vertical-align: middle; }
.dynamic-fields { margin-top: 16px; }
.dynamic-field-meta { display: flex; gap: 12px; margin-bottom: 6px; color: var(--text-color-secondary, #909399); font-size: 12px; }
.range-warning { margin-top: 6px; color: var(--el-color-danger); font-size: 12px; }
.dynamic-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 16px; }
</style>
