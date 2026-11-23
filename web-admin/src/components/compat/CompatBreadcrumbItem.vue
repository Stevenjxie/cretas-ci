<script setup lang="ts">
import { inject } from 'vue';
import type { RouteLocationRaw } from 'vue-router';
import { breadcrumbSeparator } from './breadcrumbContext';
defineProps<{ to?: RouteLocationRaw; replace?: boolean }>();
const separator = inject(breadcrumbSeparator, undefined);
</script>
<template>
  <li class="inline-flex items-center gap-2">
    <ULink v-if="to" :to="to" :replace="replace"><slot /></ULink>
    <span v-else><slot /></span>
    <span class="compat-crumb-separator text-muted" aria-hidden="true">
      <UIcon v-if="typeof separator?.icon.value === 'string'" :name="separator.icon.value" />
      <component v-else-if="separator?.icon.value" :is="separator.icon.value" />
      <template v-else>{{ separator?.text.value ?? '/' }}</template>
    </span>
  </li>
</template>
