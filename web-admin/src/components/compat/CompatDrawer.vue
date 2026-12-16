<script setup lang="ts">
import { computed } from 'vue';
import { length } from './vnode';
import { isLegacyOverlayEvent } from './legacyOverlay';
const props = withDefaults(defineProps<{
  modelValue?: boolean; size?: string | number; title?: string; direction?: 'rtl' | 'ltr' | 'ttb' | 'btt';
  closeOnClickModal?: boolean; closeOnPressEscape?: boolean; showClose?: boolean; destroyOnClose?: boolean;
  appendToBody?: boolean; withHeader?: boolean; modal?: boolean; beforeClose?: (done: () => void) => void;
}>(), { direction: 'rtl', size: '30%', closeOnClickModal: true, closeOnPressEscape: true, showClose: true, withHeader: true, modal: true });
const emit = defineEmits<{ 'update:modelValue': [open: boolean]; open: []; opened: []; close: []; closed: [] }>();
const side = computed(() => ({ rtl: 'right', ltr: 'left', ttb: 'top', btt: 'bottom' } as const)[props.direction]);
const vertical = computed(() => side.value === 'top' || side.value === 'bottom');
function outside(event: Event) {
  event.preventDefault();
  if (isLegacyOverlayEvent(event)) return;
  if (props.closeOnClickModal) update(false);
}
function escape(event: Event) {
  event.preventDefault();
  if (props.closeOnPressEscape) update(false);
}
function update(open: boolean) {
  if (!open && props.beforeClose) props.beforeClose(() => emit('update:modelValue', false));
  else emit('update:modelValue', open);
}
</script>

<template>
  <USlideover :open="modelValue" :side="side" :title="title" :overlay="modal" :modal="modal" :close="showClose && withHeader"
    :portal="appendToBody ?? true" :unmount-on-hide="destroyOnClose"
    :class="vertical ? '!max-h-[var(--compat-drawer-size)] !h-full' : '!max-w-[var(--compat-drawer-size)] !w-full'"
    :style="{ '--compat-drawer-size': length(size) }"
    :ui="withHeader ? undefined : { header: 'sr-only' }"
    :content="{ onPointerDownOutside: outside, onEscapeKeyDown: escape }"
    @update:open="update" @enter="emit('open')" @after:enter="emit('opened')" @leave="emit('close')" @after:leave="emit('closed')">
    <template v-if="$slots.header && withHeader" #title><slot name="header" :close="() => update(false)" /></template>
    <template #body><slot /></template>
    <template v-if="$slots.footer" #footer><slot name="footer" /></template>
  </USlideover>
</template>
