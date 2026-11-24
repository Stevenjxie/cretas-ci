<script setup lang="ts">
import { computed, type Component } from 'vue';
import { elementColor, elementSize } from './nuxtValues';

const props = defineProps<{
  type?: string; size?: string; icon?: string | Component; loadingIcon?: string | Component;
  link?: boolean; text?: boolean; plain?: boolean; round?: boolean; circle?: boolean;
  nativeType?: 'button' | 'submit' | 'reset'; disabled?: boolean; loading?: boolean; autofocus?: boolean;
}>();
const variant = computed(() => props.link ? 'link' : props.text ? 'ghost' : props.plain || !props.type ? 'outline' : 'solid');
</script>

<template>
  <UButton :type="nativeType ?? 'button'" :size="elementSize(size)" :color="elementColor(type)" :variant="variant"
    :disabled="disabled" :loading="loading" :autofocus="autofocus" class="shrink-0 whitespace-nowrap" :class="{ 'rounded-full': round || circle }"
    :icon="typeof icon === 'string' ? icon : undefined" :loading-icon="typeof loadingIcon === 'string' ? loadingIcon : undefined">
    <template v-if="(loading && typeof loadingIcon === 'object') || typeof icon === 'object' || typeof icon === 'function'" #leading>
      <component :is="loading ? (typeof loadingIcon !== 'string' && loadingIcon || undefined) : icon" v-if="!loading || loadingIcon && typeof loadingIcon !== 'string'" />
      <UIcon v-else :name="typeof loadingIcon === 'string' ? loadingIcon : 'i-lucide-loader-circle'" class="animate-spin" />
    </template>
    <slot />
  </UButton>
</template>
