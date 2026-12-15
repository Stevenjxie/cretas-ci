import { cloneVNode, defineComponent, h, ref, type PropType, type Slots, type VNode } from 'vue';
import { CompatTable, CompatTableColumn, CompatOption, CompatSelect } from '@/components/compat';
import { fieldValue, slotNodes } from '@/components/compat/vnode';
import { useT } from '@/i18n-pilot/useT';

type Row = object;
type Filter = { text: string; value: string };
type Column = {
  prop?: string; label?: string; sortable?: boolean | ''; width?: number; 'min-width'?: string;
  'column-key'?: string; filters?: Filter[];
  'filter-method'?: (value: string, row: Row) => boolean;
  'sort-method'?: (left: Row, right: Row) => number;
  'render-header'?: (scope: { column: Column }) => VNode;
};

// Keep sort and filter state above the Nuxt table so that grouped batches stay together.
export default defineComponent({
  name: 'ProductionTable',
  inheritAttrs: false,
  props: {
    data: { type: Array as PropType<Row[]>, required: true },
    grouped: Boolean,
  },
  emits: ['header-dragend'],
  setup(props, { slots, attrs, emit }) {
    const { t } = useT();
    const order = ref<{ key: string; direction: 1 | -1 }>();
    const filters = ref<Record<string, string[]>>({});
    const collapsed = ref(new Set<string>());

    function resize(event: PointerEvent, column: Column) {
      const grip = event.currentTarget as HTMLElement;
      const width = grip.closest('th')?.getBoundingClientRect().width || Number(column.width ?? column['min-width']);
      grip.setPointerCapture(event.pointerId);
      grip.onpointerup = end => {
        emit('header-dragend', Math.max(60, Math.round(width + end.clientX - event.clientX)), width,
          { property: column.prop, columnKey: column['column-key'] });
        grip.onpointerup = null;
      };
    }

    return () => {
      const nodes = slotNodes(slots.default?.() ?? []).filter(node => node.type === CompatTableColumn);
      const columns = nodes.map(node => (node.props ?? {}) as Column);
      const keyOf = (column: Column) => column.prop || column['column-key'] || column.label || '';
      const matches = (row: Row, parent?: Row) => columns.every(column => {
        const chosen = filters.value[keyOf(column)];
        return !chosen?.length || !column['filter-method'] || chosen.some(value =>
          column['filter-method']!(value, row) ||
          (parent && ['status', 'sourceProcess'].includes(keyOf(column)) && column['filter-method']!(value, parent)));
      });
      const children = (row: Row): Row[] => props.grouped ? fieldValue(row, 'children') as Row[] ?? [] : [];
      const rows = props.data.filter(row => children(row).length ? children(row).some(child => matches(child, row)) : matches(row));
      const sort = order.value;
      const active = sort && columns.find(column => keyOf(column) === sort.key);
      if (active && sort) {
        const compare = active['sort-method'] ?? ((a: Row, b: Row) =>
          String(fieldValue(a, sort.key) ?? '').localeCompare(String(fieldValue(b, sort.key) ?? ''), undefined, { numeric: true }));
        rows.sort((a, b) => sort.direction * compare(a, b));
      }
      const visible = props.grouped ? rows.flatMap(row =>
        collapsed.value.has(String(fieldValue(row, 'id'))) ? [row] : [row, ...children(row).filter(child => matches(child, row))]) : rows;

      const decorated = nodes.map((node, index) => {
        const column = columns[index]!;
        const key = keyOf(column);
        const original = node.children as Slots | null;
        const sortable = column.sortable !== undefined && column.sortable !== false;
        const direction = sort?.key === key ? sort.direction : undefined;
        function toggleSort() {
          order.value = direction === -1 ? undefined : { key, direction: direction ? -1 : 1 };
        }
        function header() {
          const button = column['render-header']?.({ column });
          return h('div', { class: 'flex items-center gap-1' }, [
            sortable ? button ? cloneVNode(button, { onClick: toggleSort }) :
              h('button', { type: 'button', onClick: toggleSort,
                'aria-label': t('production.batches_list.text_44a39c3051dd', { value1: column.label ?? '' }) }, column.label)
              : column.label,
            sortable ? direction === 1 ? '↑' : direction === -1 ? '↓' : '↕' : null,
            column.filters?.length ? h(CompatSelect, {
              multiple: true, clearable: true, size: 'small', ariaLabel: column.label,
              class: 'max-w-24', modelValue: filters.value[key] ?? [],
              'onUpdate:modelValue': (v: unknown) => { filters.value[key] = Array.isArray(v) ? v : []; },
            }, () => column.filters!.map(item => h(CompatOption, { label: item.text, value: item.value }))) : null,
            props.grouped && (column.prop || column['column-key']) ? h('span', {
              class: 'ml-auto w-2 h-6 cursor-col-resize touch-none border-r border-default',
              onPointerdown: (event: PointerEvent) => resize(event, column),
            }) : null,
          ]);
        }
        const result = cloneVNode(node);
        const contentSlots: Record<string, unknown> = { ...original, header };
        result.children = contentSlots;
        if (props.grouped && index === 0) {
          contentSlots.default = (scope: { row: Row }) => {
            const content = original?.default?.(scope);
            if (!children(scope.row).length) return content;
            const id = String(fieldValue(scope.row, 'id'));
            const folded = collapsed.value.has(id);
            return h('button', {
              type: 'button', class: 'flex items-center gap-2', 'aria-expanded': !folded,
              onClick: () => { if (folded) collapsed.value.delete(id); else collapsed.value.add(id); },
            }, [folded ? '›' : '⌄', content]);
          };
        }
        return result;
      });
      // UTable applies class to its scroll wrapper. Fixed layout needs an explicit table width.
      return h(CompatTable, {
        ...attrs, data: visible, rowKey: 'id',
        class: [attrs.class, '[&>table]:w-full [&>table]:table-fixed'],
      }, { default: () => decorated });
    };
  },
});
