<script setup lang="ts">
import { ref, useSlots } from 'vue';
import { CompatCollapseItem, CompatSlot } from './declarations';
import { slotNodes } from './vnode';
type Name = string | number;
type Model = Name | Name[];
const props = defineProps<{ modelValue?: Model; accordion?: boolean }>();
const emit = defineEmits<{ 'update:modelValue': [value: Model]; change: [value: Model] }>();
const slots = useSlots();
const local = ref<Model>([]);
function items() {
  return slotNodes(slots.default?.() ?? []).filter(node => node.type === CompatCollapseItem).map((node, index) => ({
    node, name: (node.props?.name ?? String(index)) as Name, value: String(index), label: String(node.props?.title ?? ''),
    disabled: !!(node.props?.disabled || node.props?.disabled === ''),
  }));
}
function current() {
  const model = props.modelValue ?? local.value;
  const names = Array.isArray(model) ? model : [model];
  const values = items().filter(item => names.includes(item.name)).map(item => item.value);
  return props.accordion ? values[0] : values;
}
function update(value: string | string[] | undefined) {
  const values = Array.isArray(value) ? value : [value];
  const names = items().filter(item => values.includes(item.value)).map(item => item.name);
  const next = props.accordion ? names[0] ?? '' : names;
  local.value = next;
  emit('update:modelValue', next);
  emit('change', next);
}
</script>

<template>
  <UAccordion :items="items()" :model-value="current()" :type="accordion ? 'single' : 'multiple'" collapsible
    :unmount-on-hide="false" @update:model-value="update">
    <template #default="{ item }">
      <CompatSlot v-if="item.node.children && typeof item.node.children === 'object' && 'title' in item.node.children" :node="item.node" name="title" />
      <template v-else>{{ item.label }}</template>
    </template>
    <template #body="{ item }"><CompatSlot :node="item.node" /></template>
  </UAccordion>
</template>
