<script setup lang="ts">
import type { Component } from 'vue';
import { i18n } from '@/i18n';
const { t } = i18n.global;
defineProps<{ title?: string; content?: string; icon?: string | Component }>();
const emit = defineEmits<{ back: [] }>();
</script>
<template>
  <header class="flex flex-col gap-3">
    <slot name="breadcrumb" />
    <div class="flex flex-wrap items-center gap-3">
      <UButton color="neutral" variant="ghost" type="button"
        :icon="typeof icon === 'string' ? icon : icon || $slots.icon ? undefined : 'i-lucide-arrow-left'" @click="emit('back')">
        <template v-if="(icon && typeof icon !== 'string') || $slots.icon" #leading>
          <slot name="icon"><component v-if="icon && typeof icon !== 'string'" :is="icon" /></slot>
        </template>
        <slot name="title">{{ title ?? t('common.action.back') }}</slot>
      </UButton>
      <span class="grow font-medium"><slot name="content">{{ content }}</slot></span>
      <slot name="extra" />
    </div>
    <slot />
  </header>
</template>
