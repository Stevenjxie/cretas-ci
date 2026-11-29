<script setup lang="ts">
import { ref, useSlots, watch } from 'vue';
import { CompatTabPane, CompatSlot } from './declarations';
import { slotNodes } from './vnode';
type Name = string | number;
const props = defineProps<{
  modelValue?: Name; type?: 'card' | 'border-card' | ''; tabPosition?: 'top' | 'bottom' | 'left' | 'right';
  stretch?: boolean; beforeLeave?: (target: Name, current: Name) => unknown;
}>();
const emit = defineEmits<{ 'update:modelValue': [name: Name]; 'tab-change': [name: Name] }>();
const local = ref<Name>();
const visited = ref(new Set<Name>());
watch(() => props.modelValue, value => {
  if (value !== undefined) visited.value.add(value);
}, { immediate: true });
const slots = useSlots();
function items() {
  return slotNodes(slots.default?.() ?? []).filter(node => node.type === CompatTabPane).map((node, index) => ({
    node, value: (node.props?.name ?? String(index)) as Name, label: String(node.props?.label ?? ''),
    disabled: !!(node.props?.disabled || node.props?.disabled === ''), lazy: !!(node.props?.lazy || node.props?.lazy === ''),
  }));
}
async function update(value: Name) {
  const current = props.modelValue ?? local.value ?? items()[0]?.value;
  if (value === current) return;
  try { if (current !== undefined && await props.beforeLeave?.(value, current) === false) return; }
  catch { return; }
  if (current !== undefined) visited.value.add(current);
  visited.value.add(value);
  local.value = value;
  emit('update:modelValue', value);
  emit('tab-change', value);
}
</script>

<template>
  <UTabs :items="items()" :model-value="modelValue ?? local ?? items()[0]?.value"
    :orientation="tabPosition === 'left' || tabPosition === 'right' ? 'vertical' : 'horizontal'"
    :class="{ 'flex-col-reverse': tabPosition === 'bottom', 'flex-row-reverse': tabPosition === 'right' }"
    :ui="stretch ? { list: 'w-full', trigger: 'flex-1' } : undefined"
    :variant="type ? 'pill' : 'link'" :unmount-on-hide="false" @update:model-value="update">
    <template #default="{ item }">
      <CompatSlot v-if="item.node.children && typeof item.node.children === 'object' && 'label' in item.node.children" :node="item.node" name="label" />
      <template v-else>{{ item.label }}</template>
    </template>
    <template #content="{ item }">
      <CompatSlot v-if="!item.lazy || visited.has(item.value) || item.value === (modelValue ?? local ?? items()[0]?.value)" :node="item.node" />
    </template>
  </UTabs>
</template>
