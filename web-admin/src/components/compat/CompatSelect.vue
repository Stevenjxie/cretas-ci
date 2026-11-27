<script setup lang="ts" generic="T extends string | number | boolean | (string | number | boolean)[] | null | undefined">
import { useT } from '@/i18n-pilot/useT';
import { computed, ref, useSlots, type VNode } from 'vue';
import { i18n } from '@/i18n';
import { slotNodes } from './vnode';
import CompatOption from './CompatOption';
import { CompatOptionGroup, CompatSlot } from './declarations';

const { t: localize } = useT();
const { t } = i18n.global;

type Value = string | number | boolean;
type Model = Value | Value[] | null | undefined;
// Nuxt UI reserves the empty string for clearing the selection.
const emptyOption = Object.freeze({ empty: true });
type MenuValue = Value | typeof emptyOption;
const toMenuValue = (value: Value): MenuValue => value === '' ? emptyOption : value;
const fromMenuValue = (value: MenuValue): Value => typeof value === 'object' ? '' : value;
const model = defineModel<T>();
const menuModel = computed(() => Array.isArray(model.value)
  ? model.value.map(toMenuValue)
  : model.value === '' ? undefined : model.value ?? undefined);
const props = defineProps<{
  multiple?: boolean; disabled?: boolean; clearable?: boolean; filterable?: boolean;
  loading?: boolean; loadingText?: string; teleported?: boolean; popperClass?: string;
  allowCreate?: boolean; defaultFirstOption?: boolean; collapseTags?: boolean; collapseTagsTooltip?: boolean;
  filterMethod?: (value: string) => void; placeholder?: string; size?: 'small' | 'default' | 'large'; name?: string; id?: string; ariaLabel?: string;
  searchInputAttrs?: Record<string, string>;
  menuPlacement?: { side: 'top' | 'right' | 'bottom' | 'left'; align?: 'start' | 'center' | 'end'; sideOffset?: number };
}>();
const emit = defineEmits<{ change: [value: NonNullable<T>]; clear: []; 'visible-change': [open: boolean] }>();
const slots = useSlots();
const size = computed(() => props.size === 'small' ? 'sm' : props.size === 'large' ? 'lg' : 'md');
type Item = { value: MenuValue; label: string; disabled?: boolean; node?: VNode; type?: 'label' };
const search = ref('');
const root = ref<HTMLElement>();
const created = ref<string[]>([]);
function option(node: VNode, disabled = false): Item {
  return {
    value: toMenuValue(node.props?.value as Value), label: String(node.props?.label ?? node.props?.value ?? ''),
    disabled: disabled || ('disabled' in (node.props ?? {}) && node.props?.disabled !== false), node,
  };
}
function options(nodes: VNode[], disabled = false) {
  return slotNodes(nodes).filter(node => node.type === CompatOption).map(node => option(node, disabled));
}
function items(): Item[][] {
  const groups: Item[][] = [[]];
  for (const node of slotNodes(slots.default?.() ?? [])) {
    if (node.type === CompatOption) groups.at(-1)?.push(option(node));
    if (node.type === CompatOptionGroup) {
      const children = node.children;
      const content = children && typeof children === 'object' && !Array.isArray(children) ? children.default : undefined;
      const group = options(typeof content === 'function' ? content() : [],
        'disabled' in (node.props ?? {}) && node.props?.disabled !== false);
      groups.push([{ type: 'label', value: '', label: String(node.props?.label ?? '') }, ...group], []);
    }
  }
  groups.at(-1)?.push(...created.value.map(value => ({ value, label: value })));
  return groups.filter(group => group.length);
}
function itemsForMenu() {
  const groups = items();
  return groups.length < 2 ? groups[0] ?? [] : groups;
}
function create(value: string) {
  if (!created.value.includes(value)) created.value.push(value);
  update(props.multiple ? [...(Array.isArray(model.value) ? model.value : []), value] : value);
}
function focus() { root.value?.querySelector('button')?.focus(); }
function blur() { root.value?.querySelector('button')?.blur(); }
defineExpose({ focus, blur });
function update(value: Model) { model.value = value as T; emit('change', value as NonNullable<T>); }
function updateFromMenu(value: MenuValue | MenuValue[] | null | undefined) {
  if (value == null) {
    update(value === null ? null : undefined);
    return;
  }
  update(Array.isArray(value) ? value.map(fromMenuValue) : fromMenuValue(value));
}
function clear() { update(props.multiple ? [] : undefined); emit('clear'); }
</script>

<template>
  <div ref="root" class="inline-flex min-w-0 items-center gap-1">
    <USelectMenu :id="id" :name="name" :aria-label="ariaLabel" :size="size" :disabled="disabled" :search-input="filterable ? searchInputAttrs ?? true : false" :multiple="multiple"
      :items="loading ? [] : itemsForMenu()" v-model:search-term="search" :model-value="menuModel" value-key="value" :placeholder="placeholder"
       :portal="teleported ?? true" :content="menuPlacement"
       :ui="{ content: popperClass }" :create-item="allowCreate && !loading"
      :highlight-on-hover="defaultFirstOption" :ignore-filter="Boolean(filterMethod)"
      @create="create" @update:search-term="filterMethod?.($event)" @update:open="emit('visible-change', $event)" @update:model-value="updateFromMenu">
      <template v-if="loading || $slots.empty" #empty>
        <slot v-if="loading" name="loading">{{ loadingText ?? t('common.status.loading') }}</slot>
        <slot v-else name="empty" />
      </template>
      <template #item-label="{ item }">
        <CompatSlot v-if="item.node?.children" :node="item.node" />
        <template v-else>{{ item.label }}</template>
      </template>
      <template v-if="collapseTags" #default="{ modelValue }">
        <span v-if="Array.isArray(modelValue) && modelValue.length"
          :title="collapseTagsTooltip ? modelValue.map(value => items().flat().find(item => item.value === value)?.label ?? value).join(', ') : undefined">
          {{ items().flat().find(item => item.value === modelValue[0])?.label ?? modelValue[0] }}
          {{ modelValue.length > 1 ? '+' + (modelValue.length - 1) : '' }}
        </span>
        <span v-else class="text-dimmed">{{ placeholder }}</span>
      </template>
    </USelectMenu>
    <UButton v-if="clearable && (Array.isArray(model) ? model.length > 0 : model != null && model !== '')"
      :aria-label="localize('common.compatselect.aria_label_5288519d856d')" type="button" size="xs" color="neutral" variant="ghost" icon="i-lucide-x" :disabled="disabled" @click="clear" />
  </div>
</template>
