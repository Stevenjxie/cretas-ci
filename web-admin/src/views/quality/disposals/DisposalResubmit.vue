<script setup lang="ts">
/** 审批退回的报损申请: 显示退回原因 (含剩余实物), 改数量后重新提交。不自动按剩余数量处理。 */
import { computed, ref } from 'vue';
import { put } from '@/api/request';
import { useT } from '@/i18n-pilot/useT';

const props = defineProps<{
  factoryId: string;
  disposal: { id: number | string; disposalQuantity?: unknown; rejectReason?: unknown; quantityUnit?: unknown };
}>();
const emit = defineEmits<{ done: [] }>();
const { t } = useT();   // 财务路由下也用这一页, 由 useT 按 key 装目录
const label = (key: string) => t(`quality.disposals.${key}`);

const open = ref(false);
const quantity = ref<number | null>(null);
const submitting = ref(false);
const original = computed(() => Number(props.disposal.disposalQuantity) || 0);
const unit = computed(() => (typeof props.disposal.quantityUnit === 'string' ? props.disposal.quantityUnit : ''));
const ready = computed(() => quantity.value != null && quantity.value > 0 && quantity.value < original.value);

function start() {
  quantity.value = null;
  open.value = true;
}

async function submit() {
  if (!ready.value || submitting.value) return;
  submitting.value = true;
  try {
    const result = await put(`/${props.factoryId}/disposal-records/${props.disposal.id}`, { disposalQuantity: quantity.value });
    if (result.success) {
      open.value = false;
      emit('done');
    }
  } catch {
    // 拦截器已弹出后端原文 (最多可报损多少); 保留弹窗改数量
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <span>
    <UButton size="sm" variant="link" data-testid="disposal-resubmit" data-activity-action="disposal.resubmit.open"
      @click="start">{{ label('changeAndResubmit') }}</UButton>
    <UModal v-model:open="open" :title="label('changeAndResubmit')" :ui="{ footer: 'justify-end' }">
      <template #body>
        <div class="space-y-4">
          <UAlert v-if="disposal.rejectReason" color="warning" variant="subtle" :title="String(disposal.rejectReason)"
            :description="label('sampledHint')" />
          <UFormField :label="label('newQuantity')">
            <UInputNumber v-model="quantity" :min="0" :max="original" :step-snapping="false" :increment="false"
              :decrement="false" size="lg" class="w-40" data-testid="disposal-resubmit-quantity" />
            <span class="ml-2">{{ unit }}</span>
          </UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" size="lg" @click="open = false">{{ label('back') }}</UButton>
        <UButton size="lg" :loading="submitting" :disabled="!ready || submitting" data-testid="disposal-resubmit-submit"
          @click="submit">{{ label('resubmit') }}</UButton>
      </template>
    </UModal>
  </span>
</template>
