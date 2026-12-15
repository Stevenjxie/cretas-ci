import { mount } from '@vue/test-utils';
import { h, nextTick, reactive, ref } from 'vue';
import { expect, it, vi } from 'vitest';
import { CompatSelect, CompatTable, CompatTableColumn } from '@/components/compat';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import ProductionTable from '../ProductionTable';

it('accepts the reactive row passed back by Nuxt UI for plain data', () => {
  const row = { id: 'QA-2' };
  const table = ref<{ toggleRowSelection: (value: object, checked: boolean) => void }>();
  const selected = vi.fn();
  mount({
    render: () => h(CompatTable, { ref: table, data: [row], rowKey: 'id', onSelectionChange: selected },
      () => h(CompatTableColumn, { type: 'selection' })),
  }, { global: { stubs: nuxtPilotStubs } });
  table.value!.toggleRowSelection(reactive(row), true);
  expect(selected).toHaveBeenCalledWith([row]);
});

it('sorts numeric values, filters the current page and clears hidden print selections', async () => {
  const rows = ref([{ id: 'A', quantity: 12 }, { id: 'B', quantity: 2 }]);
  const selected = vi.fn();
  const wrapper = mount({
    render: () => h(ProductionTable, { data: rows.value, onSelectionChange: selected }, () => [
      h(CompatTableColumn, { type: 'selection' }),
      h(CompatTableColumn, { prop: 'quantity', label: 'Qty', sortable: true,
        'sort-method': (a: { quantity: number }, b: { quantity: number }) => a.quantity - b.quantity }),
      h(CompatTableColumn, { prop: 'id', label: 'ID', filters: [{ text: 'B', value: 'B' }],
        'filter-method': (id: string, row: { id: string }) => row.id === id }),
    ]),
  }, { global: { stubs: nuxtPilotStubs } });
  const body = () => wrapper.findAll('tbody tr').map(row => row.text());
  expect(body()).toEqual(['12A', '2B']);
  await wrapper.get('thead button').trigger('click');
  expect(body()).toEqual(['2B', '12A']);
  await wrapper.get('thead input').setValue(true);
  expect(selected).toHaveBeenLastCalledWith([rows.value[1], rows.value[0]]);
  wrapper.getComponent(CompatSelect).vm.$emit('update:modelValue', ['B']);
  await nextTick();
  expect(body()).toEqual(['2B']);
  expect(selected).toHaveBeenLastCalledWith([rows.value[1]]);
  wrapper.getComponent(CompatSelect).vm.$emit('update:modelValue', []);
  await nextTick();
  expect(body()).toEqual(['2B', '12A']);
  rows.value = [{ id: 'C', quantity: 9 }];
  await nextTick();
  expect(body()).toEqual(['9C']);
  expect(selected).toHaveBeenLastCalledWith([]);
});
