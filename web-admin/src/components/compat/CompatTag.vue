<script setup lang="ts">
import type { Component } from 'vue';
import { i18n } from '@/i18n';
import { elementColor, elementSize } from './nuxtValues';
const { t } = i18n.global;
defineProps<{ type?: string; size?: string; effect?: string; round?: boolean; closable?: boolean; icon?: string | Component }>();
const emit = defineEmits<{ close: [event: MouseEvent] }>();
</script>

<template>
  <UBadge :color="elementColor(type, 'primary')" :size="elementSize(size)" :class="{ 'rounded-full': round }"
    :variant="effect === 'dark' ? 'solid' : effect === 'plain' ? 'outline' : 'soft'">
    <UIcon v-if="typeof icon === 'string'" :name="icon" />
    <component v-else-if="icon" :is="icon" />
    <slot />
    <button v-if="closable" type="button" :aria-label="t('common.action.close')" class="inline-flex items-center" @click.stop="emit('close', $event)">
      <UIcon name="i-lucide-x" />
    </button>
  </UBadge>
</template>
