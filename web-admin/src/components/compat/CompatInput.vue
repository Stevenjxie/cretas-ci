<script setup lang="ts">
import { computed, ref, useAttrs, type Component, type StyleValue } from 'vue';
import { i18n } from '@/i18n';
const { t } = i18n.global;
defineOptions({ inheritAttrs: false });
const props = defineProps<{
  modelValue?: string | number | null; type?: string; clearable?: boolean; disabled?: boolean;
  readonly?: boolean; showPassword?: boolean; prefixIcon?: string | Component; suffixIcon?: string | Component;
  showWordLimit?: boolean; maxlength?: string | number; size?: string;
}>();
const emit = defineEmits<{
  'update:modelValue': [value: string]; input: [value: string]; change: [value: string]; clear: [];
}>();
const attrs = useAttrs();
const revealed = ref(false);
const root = ref<HTMLElement>();
const inputType = computed(() => props.showPassword ? (revealed.value ? 'text' : 'password') : props.type);
const size = computed(() => props.size === 'large' ? 'lg' : props.size === 'small' ? 'sm' : 'md');
function update(value: string | number | undefined) {
  const text = String(value ?? '');
  emit('update:modelValue', text);
  emit('input', text);
}
function change(event: Event) { emit('change', (event.target as HTMLInputElement).value); }
function focus() { root.value?.querySelector<HTMLInputElement | HTMLTextAreaElement>('input, textarea')?.focus(); }
function blur() { root.value?.querySelector<HTMLInputElement | HTMLTextAreaElement>('input, textarea')?.blur(); }
function select() { root.value?.querySelector<HTMLInputElement | HTMLTextAreaElement>('input, textarea')?.select(); }
function clear() { update(''); emit('change', ''); emit('clear'); focus(); }
defineExpose({ focus, blur, select });
</script>

<template>
  <div ref="root" class="relative inline-flex min-w-0 flex-col" :class="attrs.class" :style="attrs.style as StyleValue">
    <UTextarea v-if="type === 'textarea'" v-bind="{ ...attrs, class: undefined, style: undefined }"
      class="w-full" :model-value="modelValue ?? ''" :size="size" :maxlength="Number(maxlength) || undefined"
      :disabled="disabled" :readonly="readonly" @update:model-value="update" @change="change" />
    <UButton v-if="type === 'textarea' && clearable && String(modelValue ?? '') && !readonly && !disabled" type="button"
      size="xs" variant="ghost" color="neutral" :aria-label="t('common.action.clear')" class="self-end" icon="i-lucide-x" @click="clear" />
    <div v-if="type !== 'textarea'" class="flex items-stretch">
      <slot name="prepend" />
      <UInput v-bind="{ ...attrs, class: undefined, style: undefined }" class="w-full" :size="size"
        :model-value="modelValue ?? ''" :type="inputType" :maxlength="maxlength"
        :disabled="disabled" :readonly="readonly" @update:model-value="update" @change="change">
        <template v-if="prefixIcon || $slots.prefix" #leading>
          <slot name="prefix"><UIcon v-if="typeof prefixIcon === 'string'" :name="prefixIcon" /><component :is="prefixIcon" v-else-if="prefixIcon" /></slot>
        </template>
        <template v-if="suffixIcon || $slots.suffix || showPassword || clearable" #trailing>
          <slot name="suffix"><UIcon v-if="typeof suffixIcon === 'string'" :name="suffixIcon" /><component :is="suffixIcon" v-else-if="suffixIcon" /></slot>
          <UButton v-if="showPassword && !disabled" type="button" size="xs" variant="ghost" color="neutral"
            :aria-label="revealed ? t('common.login.hidePassword') : t('common.login.showPassword')" :icon="revealed ? 'i-lucide-eye-off' : 'i-lucide-eye'" @click="revealed = !revealed" />
          <UButton v-if="clearable && String(modelValue ?? '') && !readonly && !disabled" type="button"
            size="xs" variant="ghost" color="neutral" :aria-label="t('common.action.clear')" icon="i-lucide-x" @click="clear" />
        </template>
      </UInput>
      <slot name="append" />
    </div>
    <span v-if="showWordLimit && maxlength" class="text-right text-xs text-muted">{{ String(modelValue ?? '').length }}/{{ maxlength }}</span>
  </div>
</template>
