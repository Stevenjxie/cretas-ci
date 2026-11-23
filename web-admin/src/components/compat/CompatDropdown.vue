<script setup lang="ts" generic="Command = unknown">
import { onBeforeUnmount, ref, type VNode } from 'vue';
import { CompatDropdownMenu, CompatDropdownItem, CompatSlot } from './declarations';
import { slotNodes } from './vnode';
import { floatingPosition } from './nuxtValues';
const props = defineProps<{ trigger?: 'hover' | 'click' | 'contextmenu'; placement?: string; teleported?: boolean; disabled?: boolean }>();
const emit = defineEmits<{ command: [value: Command]; 'visible-change': [open: boolean] }>();
const slots = defineSlots<{ default?: () => VNode[]; dropdown?: () => VNode[] }>();
const open = ref(false);
function update(next: boolean) {
  if (props.disabled || next === open.value) return;
  open.value = next;
  emit('visible-change', next);
}
let hoverTimer: ReturnType<typeof setTimeout> | undefined;
function stopHoverTimer() { clearTimeout(hoverTimer); }
function isHover() { return (props.trigger ?? 'hover') === 'hover'; }
function enter() {
  if (!isHover()) return;
  stopHoverTimer();
  update(true);
}
function leave() {
  if (!isHover()) return;
  stopHoverTimer();
  hoverTimer = setTimeout(() => update(false), 150);
}
function contextOpen(event: MouseEvent) {
  if (props.trigger !== 'contextmenu') return;
  event.preventDefault();
  update(true);
}
onBeforeUnmount(stopHoverTimer);
function items() {
  const menu = slotNodes(slots.dropdown?.() ?? []).find(node => node.type === CompatDropdownMenu);
  const children = menu?.children;
  const content = children && typeof children === 'object' && !Array.isArray(children) ? children.default : undefined;
  const groups: { node: VNode; disabled: boolean; title?: string; ui?: { item: string }; onSelect: () => void }[][] = [];
  for (const node of slotNodes(typeof content === 'function' ? content() : []).filter(node => node.type === CompatDropdownItem)) {
    const title = typeof node.props?.title === 'string' ? node.props.title : undefined;
    const item = {
      node, disabled: !!(node.props?.disabled || node.props?.disabled === ''), title,
      ui: title ? { item: 'data-[disabled]:pointer-events-auto' } : undefined,
      onSelect: () => emit('command', node.props?.command as Command),
    };
    if (!groups.length || node.props?.divided || node.props?.divided === '') groups.push([]);
    groups.at(-1)?.push(item);
  }
  return groups;
}
</script>

<template>
  <UDropdownMenu :items="items()" :open="open && !disabled" :disabled="disabled" :portal="teleported ?? true"
    :content="{ ...floatingPosition(placement ?? 'bottom'), onPointerenter: stopHoverTimer, onPointerleave: leave }" @update:open="update">
    <span class="inline-flex" @pointerenter="enter" @pointerleave="leave" @contextmenu="contextOpen"><slot /></span>
    <template #item-label="{ item }"><span :title="item.title"><CompatSlot :node="item.node" /></span></template>
  </UDropdownMenu>
</template>
