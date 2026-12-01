<script setup lang="ts" generic="T extends object">
import type { TableColumn, TableProps, TableRow } from '@nuxt/ui/components/Table.vue';

defineProps<{
  data: T[]; columns: TableColumn<T>[]; getRowId: (row: T, index: number) => string;
  empty?: string; sticky?: boolean; ui?: TableProps<T>['ui']; meta?: TableProps<T>['meta'];
  loading?: boolean; getRowCanExpand?: (row: TableRow<T>) => boolean;
  columnPinning: { left: string[]; right: string[] };
}>();
const emit = defineEmits<{ select: [event: Event, row: TableRow<T>] }>();
</script>

<template>
  <UTable v-bind="$props" :column-pinning="columnPinning"
    :expanded-options="getRowCanExpand ? { getRowCanExpand } : undefined"
    @select="(event: Event, row: TableRow<T>) => emit('select', event, row)">
    <template v-if="$slots.empty" #empty><slot name="empty" /></template>
    <template v-if="$slots.expanded" #expanded="{ row }"><slot name="expanded" :row="row" /></template>
  </UTable>
</template>
