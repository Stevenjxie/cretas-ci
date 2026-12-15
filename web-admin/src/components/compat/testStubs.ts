import { defineComponent, h, ref, type PropType, type VNodeChild } from 'vue';

const pass = { template: '<div><slot name="header" /><slot /><slot name="footer" /></div>' };
type Column = {
  id?: string; header?: unknown; accessorKey?: string; accessorFn?: (row: object) => unknown;
  cell?: (scope: { row: { original: object; index: number; id: string; getIsExpanded: () => boolean; toggleExpanded: () => void }; getValue: () => unknown }) => VNodeChild;
};

export const nuxtPilotStubs = {
  UButton: {
    props: ['disabled', 'loading', 'type'], emits: ['click'],
    template: '<button :disabled="disabled || loading" :type="type || \'button\'" @click="$emit(\'click\', $event)"><slot /></button>',
  },
  UInput: {
    props: ['modelValue', 'disabled', 'type', 'size', 'maxlength'], emits: ['update:modelValue'],
    template: '<input :value="modelValue" :disabled="disabled" :type="type || \'text\'" @input="$emit(\'update:modelValue\', $event.target.value)" />',
  },
  UTextarea: {
    props: ['modelValue', 'disabled', 'readonly', 'rows'], emits: ['update:modelValue'],
    template: '<textarea :value="modelValue" :rows="rows" :disabled="disabled" :readonly="readonly" @input="$emit(\'update:modelValue\', $event.target.value)" />',
  },
  UInputNumber: {
    props: ['modelValue', 'disabled', 'readonly', 'formatOptions'], emits: ['update:modelValue'],
    template: '<input type="number" :disabled="disabled" :readonly="readonly" :value="modelValue == null ? \'\' : formatOptions?.minimumFractionDigits == null ? modelValue : modelValue.toFixed(formatOptions.minimumFractionDigits)" @input="$emit(\'update:modelValue\', $event.target.value === \'\' ? undefined : Number($event.target.value))" />',
  },
  UTabs: {
    props: ['items', 'modelValue'], emits: ['update:modelValue'],
    template: '<div><div role="tablist"><button v-for="(item, index) in items" :key="item.value" role="tab" :data-value="item.value" :aria-selected="item.value === modelValue" :disabled="item.disabled" @click="$emit(\'update:modelValue\', item.value)"><slot :item="item" :index="index">{{ item.label }}</slot></button></div><template v-for="(item, index) in items" :key="item.value"><section v-show="item.value === modelValue"><slot name="content" :item="item" :index="index" /></section></template></div>',
  },
  USwitch: {
    props: ['modelValue', 'disabled'], emits: ['update:modelValue'],
    template: '<input type="checkbox" role="switch" :disabled="disabled" :checked="modelValue" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
  },
  USlideover: {
    props: ['open', 'title'], template: '<div class="drawer-stub" role="dialog" v-if="open"><slot name="title">{{ title }}</slot><slot name="body" /><slot name="footer" /></div>',
  },
  UDropdownMenu: { template: '<div><slot /></div>' },
  UAccordion: {
    props: ['items'], template: '<div><div v-for="(item, index) in items" :key="item.value"><slot :item="item" :index="index" /> <slot name="body" :item="item" :index="index" /></div></div>',
  },
  UTimeline: {
    props: ['items'], template: '<div><slot name="description" v-for="item in items" :key="item.value" :item="item" /></div>',
  },
  UTooltip: { template: '<span><slot /></span>' },
  UPopover: { template: '<span><slot /></span>' },
  UEmpty: { props: ['title', 'description'], template: '<div><slot name="title">{{ title }}</slot><slot name="description">{{ description }}</slot><slot name="actions" /></div>' },
  UIcon: true,
  URadioGroup: true,
  USeparator: pass,
  ULink: { template: '<a><slot /></a>' },
  USelectMenu: {
    props: ['items', 'modelValue', 'disabled', 'multiple'], emits: ['update:modelValue'],
    template: '<select :value="modelValue" :multiple="multiple" :disabled="disabled" @change="$emit(\'update:modelValue\', $event.target.selectedOptions[0]?._value)"><option v-for="item in items" :key="item.value" :disabled="item.disabled" :value="item.value">{{ item.label }}</option></select>',
  },
  UForm: { template: '<form><slot /></form>' },
  UFormField: {
    props: ['label', 'error'], template: '<div class="compat-field"><label><slot name="label">{{ label }}</slot></label><slot /><span v-if="error" role="alert">{{ error }}</span></div>',
  },
  UCard: pass,
  UBadge: pass,
  UCheckbox: {
    props: ['modelValue', 'disabled'], emits: ['update:modelValue'],
    template: '<input type="checkbox" :disabled="disabled" :checked="modelValue === true" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
  },
  UPagination: true,
  USelect: true,
  UAlert: { props: ['title', 'description'], template: '<div class="alert" role="alert"><slot name="title">{{ title }}</slot><slot name="description">{{ description }}</slot></div>' },
  UModal: {
    props: ['open', 'title'], template: '<div class="dialog-stub" role="dialog" :data-title="title" v-if="open"><slot name="content" /></div>',
  },
  UTable: defineComponent({
    props: {
      data: { type: Array as PropType<object[]>, default: (): object[] => [] },
      columns: {
        type: Array as PropType<Column[]>,
        default: (): Column[] => [],
      },
      getRowId: Function,
      meta: Object as PropType<{ class?: { tr?: (row: { original: object; index: number }) => string } }>,
      empty: String,
    },
    setup(props, { slots }) {
      const expanded = ref<Record<string, boolean>>({});
      return () => {
        if (!props.data.length) return h('div', slots.empty?.() ?? props.empty);
        const rows = props.data.flatMap((original, index) => {
          const id = String(props.getRowId?.(original, index) ?? index);
          const row = {
            original, index, id,
            getIsExpanded: () => Boolean(expanded.value[id]),
            toggleExpanded: () => { expanded.value[id] = !expanded.value[id]; },
          };
          const cells = props.columns.map((column, columnIndex) => {
            const key = column.id ?? column.accessorKey ?? String(columnIndex);
            const getValue = () => column.accessorFn ? column.accessorFn(original)
              : (original as Record<string, unknown>)[column.accessorKey ?? ''];
            const slot = slots[`${key}-cell`];
            const value = slot ? slot({ row, getValue }) : column.cell ? column.cell({ row, getValue }) : String(getValue() ?? '');
            return h('td', { key }, [value]);
          });
          const dataRow = h('tr', { key: id, class: props.meta?.class?.tr?.(row) }, cells);
          return row.getIsExpanded() && slots.expanded
            ? [dataRow, h('tr', { key: id + '-details' }, [h('td', { colspan: props.columns.length }, slots.expanded({ row }))])]
            : [dataRow];
        });
        const head = props.columns.map((column, columnIndex) =>
          h('th', { key: column.id ?? column.accessorKey ?? String(columnIndex) }, typeof column.header === 'function' ? [(column.header as () => VNodeChild)()] : typeof column.header === 'string' ? column.header : ''));
        return h('table', [h('thead', [h('tr', head)]), h('tbody', rows)]);
      };
    },
  }),
};
