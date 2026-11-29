<script setup lang="ts">
/**
 * 多页签容器里包住单个页签 (B525)：页签里的数据页照常 usePageAiContexts，
 * 但只有 active=true (当前页签) 时它的上下文才交给「问 AI」抽屉。
 */
import { providePageAiScope } from './pageAiChat';

const props = defineProps<{ active: boolean }>();
providePageAiScope(() => props.active);
</script>

<template>
  <slot />
</template>
