<script setup lang="ts">
import { useSlots } from 'vue';
import { CompatStep, CompatSlot } from './declarations';
import { slotNodes, length } from './vnode';
import { elementColor } from './nuxtValues';
withDefaults(defineProps<{
  active?: number; direction?: 'horizontal' | 'vertical'; finishStatus?: string; processStatus?: string;
  alignCenter?: boolean; simple?: boolean; space?: string | number;
}>(), { active: 0, finishStatus: 'primary', processStatus: 'primary' });
const slots = useSlots();
function items() {
  return slotNodes(slots.default?.() ?? []).filter(node => node.type === CompatStep).map((node, index) => ({
    node, value: index, title: String(node.props?.title ?? ''), description: String(node.props?.description ?? ''),
  }));
}
</script>

<template>
  <UStepper :items="items()" :model-value="active" :orientation="direction"
    :color="elementColor(processStatus, 'primary')" :size="simple ? 'sm' : 'md'"
    :style="space ? { '--compat-step-space': length(space) } : undefined"
    :ui="{ item: space ? 'basis-[var(--compat-step-space)] grow-0' : undefined, wrapper: alignCenter ? 'text-center' : undefined }">
    <template #indicator="{ item }">
      <CompatSlot v-if="item.node.children && typeof item.node.children === 'object' && 'icon' in item.node.children" :node="item.node" name="icon" />
      <component v-else-if="item.node.props?.icon && typeof item.node.props.icon !== 'string'" :is="item.node.props.icon" class="size-4" />
      <UIcon v-else-if="item.node.props?.icon" :name="item.node.props.icon" class="size-4" />
      <UIcon v-else-if="item.value < active && finishStatus === 'success'" name="i-lucide-check" class="size-4" />
      <template v-else>{{ item.value + 1 }}</template>
    </template>
    <template #title="{ item }">
      <CompatSlot v-if="item.node.children && typeof item.node.children === 'object' && 'title' in item.node.children" :node="item.node" name="title" />
      <template v-else>{{ item.title }}</template>
    </template>
    <template #description="{ item }">
      <CompatSlot v-if="item.node.children && typeof item.node.children === 'object' && 'description' in item.node.children" :node="item.node" name="description" />
      <template v-else>{{ item.description }}</template>
    </template>
  </UStepper>
</template>
