<script setup lang="ts">
import type { Component } from 'vue';
import { elementColor } from './nuxtValues';
defineProps<{ href?: string; type?: string; underline?: 'always' | 'hover' | 'never' | boolean; disabled?: boolean; icon?: string | Component; target?: string; rel?: string }>();
</script>
<template>
  <ULink :to="href" :disabled="disabled" :target="target" :rel="rel"
    :class="[
      { 'underline': underline === true || underline === 'always', 'hover:underline': underline == null || underline === 'hover' },
      { 'text-primary': elementColor(type) === 'primary', 'text-success': type === 'success', 'text-warning': type === 'warning',
        'text-error': elementColor(type) === 'error', 'text-info': type === 'info' },
    ]">
    <UIcon v-if="typeof icon === 'string'" :name="icon" />
    <component v-else-if="icon" :is="icon" />
    <slot />
  </ULink>
</template>
