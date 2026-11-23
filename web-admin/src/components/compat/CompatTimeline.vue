<script setup lang="ts">
import { useSlots } from 'vue';
import { CompatTimelineItem, CompatSlot } from './declarations';
import { slotNodes } from './vnode';
const slots = useSlots();
function items() {
  return slotNodes(slots.default?.() ?? []).filter(node => node.type === CompatTimelineItem).map((node, index) => ({
    node, value: index, timestamp: String(node.props?.timestamp ?? ''),
    dateFirst: node.props?.placement === 'top',
  }));
}
</script>
<template>
  <UTimeline :items="items()" :default-value="items().length - 1">
    <template #description="{ item }">
      <div v-if="item.dateFirst && item.timestamp" class="mb-1 text-xs text-muted">{{ item.timestamp }}</div>
      <CompatSlot :node="item.node" />
      <div v-if="!item.dateFirst && item.timestamp" class="mt-1 text-xs text-muted">{{ item.timestamp }}</div>
    </template>
  </UTimeline>
</template>
