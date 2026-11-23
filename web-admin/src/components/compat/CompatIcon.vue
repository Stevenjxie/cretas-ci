<script setup lang="ts">
import type { Component } from 'vue';
import { length } from './vnode';
defineProps<{ size?: number | string; color?: string; icon?: string | Component }>();
</script>

<template>
  <span class="inline-flex shrink-0 items-center justify-center [&>svg]:size-[1em]" :style="{ fontSize: length(size), color }">
    <slot><UIcon v-if="typeof icon === 'string'" :name="icon" /><component v-else-if="icon" :is="icon" /></slot>
  </span>
</template>
