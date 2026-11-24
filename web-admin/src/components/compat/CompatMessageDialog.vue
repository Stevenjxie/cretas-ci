<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { defineComponent, onBeforeUnmount, ref } from 'vue';
import CompatDialog from './CompatDialog.vue';
import type { BoxResult, BoxOptions, BoxMode, Text } from './messageContracts';

const { t: localize } = useT();

const props = defineProps<{ mode: BoxMode; title: string; message: Text; options: BoxOptions }>();
const emit = defineEmits<{ close: [result: BoxResult] }>();
const open = ref(true);
const value = ref(props.options.inputValue ?? '');
const error = ref('');
let completed = false;
const Message = defineComponent({ setup: () => () =>
  typeof props.message === 'function' ? props.message() : props.message });
function answer(action: BoxResult['action']) {
  if (completed) return;
  if (action === 'confirm' && props.mode === 'prompt') {
    const validator = props.options.inputValidator?.(value.value);
    const pattern = props.options.inputPattern;
    if (pattern) pattern.lastIndex = 0;
    if (validator === false || typeof validator === 'string' || (pattern && !pattern.test(value.value))) {
      error.value = typeof validator === 'string' ? validator : props.options.inputErrorMessage ?? localize('common.compatmessagedialog.text_4dd5b9b6b50d');
      return;
    }
  }
  completed = true;
  emit('close', { action, value: value.value });
}
onBeforeUnmount(() => { if (!completed) answer('close'); });
</script>

<template>
  <CompatDialog v-model="open" :title="title" :custom-style="options.customStyle"
    :close-on-click-modal="options.closeOnClickModal ?? mode !== 'alert'"
    :close-on-press-escape="options.closeOnPressEscape ?? mode !== 'alert'" :show-close="options.showClose ?? true"
    :before-close="() => answer('close')" destroy-on-close>
    <p v-if="options.dangerouslyUseHTMLString && typeof message === 'string'" class="whitespace-pre-line" v-html="message" />
    <p v-else class="whitespace-pre-line"><Message /></p>
    <UFormField v-if="mode === 'prompt'" :error="error" class="mt-3">
      <UInput v-model="value" :type="options.inputType ?? 'text'" :placeholder="options.inputPlaceholder"
        :aria-label="localize('common.compatmessagedialog.aria_label_6495aeb002d4')" autofocus @keydown.enter.prevent="answer('confirm')" />
    </UFormField>
    <template #footer>
      <UButton v-if="options.showCancelButton ?? mode !== 'alert'" color="neutral" variant="outline"
        :class="options.cancelButtonClass" @click="answer('cancel')">{{ options.cancelButtonText ?? localize('common.compatmessagedialog.text_2cd0f3be8738') }}</UButton>
      <UButton v-if="options.showConfirmButton ?? true" :color="options.type || 'primary'" :class="options.confirmButtonClass"
        @click="answer('confirm')">{{ options.confirmButtonText ?? localize('common.compatmessagedialog.text_fac2a67ad878') }}</UButton>
    </template>
  </CompatDialog>
</template>
