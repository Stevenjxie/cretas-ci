<script setup lang="ts">
import { ref } from 'vue';
import { floatingPosition } from './nuxtValues';
import { length } from './vnode';
const props = withDefaults(defineProps<{
  visible?: boolean; title?: string; content?: string; width?: string | number; trigger?: 'click' | 'hover';
  placement?: string; showAfter?: number; hideAfter?: number; teleported?: boolean; showArrow?: boolean; disabled?: boolean;
}>(), { visible: undefined, trigger: 'hover', placement: 'bottom', teleported: true, showArrow: true });
const emit = defineEmits<{ 'update:visible': [open: boolean]; show: []; hide: [] }>();
const open = ref(false);
function update(value: boolean) {
  if (props.disabled) return;
  open.value = value;
  emit('update:visible', value);
  if (value) emit('show');
  else emit('hide');
}
</script>

<template>
  <UPopover :open="!disabled && (visible ?? open)" :mode="trigger" :content="floatingPosition(placement)"
    :open-delay="showAfter" :close-delay="hideAfter" :portal="teleported" :arrow="showArrow" @update:open="update">
    <template #default><slot name="reference" /></template>
    <template #content>
      <div class="max-w-[90vw] p-3" :style="{ width: length(width) }">
        <div v-if="title" class="font-medium">{{ title }}</div>
        <slot>{{ content }}</slot>
      </div>
    </template>
  </UPopover>
</template>
