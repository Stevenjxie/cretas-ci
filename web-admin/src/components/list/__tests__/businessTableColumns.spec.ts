import { beforeEach, describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import { mount } from '@vue/test-utils';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import ProductionTable from '@/views/production/ProductionTable';
import { sourceWithChinese } from '@/i18n-pilot/sourceForTests';
import { useT } from '@/i18n-pilot/useT';
import {
  normalizeVisibleColumnKeys,
  readVisibleColumnKeys,
} from '../businessTableColumns';

describe('business list column contract', () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  it('keeps only known unique columns and enforces the configured maximum', () => {
    expect(normalizeVisibleColumnKeys(
      ['date', 'unknown', 'date', 'amount', 'source'],
      ['date', 'amount', 'source'],
      ['date'],
      2,
    )).toEqual(['date', 'amount']);
  });

  it('falls back to valid defaults when persisted selection is empty or malformed', () => {
    window.localStorage.setItem('columns', '{broken json');
    expect(readVisibleColumnKeys(
      'columns',
      ['date', 'amount', 'source'],
      ['date', 'source'],
      2,
    )).toEqual(['date', 'source']);
  });

  it('drops price columns that are no longer available after a permission change', () => {
    window.localStorage.setItem('columns', JSON.stringify(['date', 'amount']));
    expect(readVisibleColumnKeys(
      'columns',
      ['date', 'source'],
      ['date', 'source'],
      2,
    )).toEqual(['date']);
  });
});

describe('sales, procurement and production list integration', () => {
  const salesSource = readSource('../../../views/sales/orders/list.vue');
  const procurementSource = sourceWithChinese(readSource('../../../views/procurement/orders/list.vue'));
  const productionSource = readSource('../../../views/production/plans/list.vue');
  const batchesSource = readSource('../../../views/production/batches/list.vue');

  it('sales list (Nuxt UI UTable) keeps the shared grid class and limited column selector', () => {
    expect(salesSource).toContain('business-list-table');
    expect(salesSource).toContain('<ListColumnSelector');
    expect(salesSource).toContain('<UTable');
  });

  it('procurement list (Nuxt UI UTable) keeps the shared grid class, fixed layout and limited column selector', () => {
    expect(procurementSource).toMatch(/<UTable[\s\S]{0,800}class="[^"]*\bbusiness-list-table\b/);
    expect(procurementSource).toContain("base: 'table-fixed w-full'");
    expect(procurementSource).toContain('<ListColumnSelector');
  });

  it('limits the production plan column selector to six columns', () => {
    expect(productionSource).toMatch(/<ListColumnSelector\s[^>]*:max="productionColumnMax"/);
    expect(productionSource).toContain('const productionColumnMax = 6');
  });

  it.each([
    ['plans', productionSource, 'business-list-table', false],
    ['batches', batchesSource, 'resizable-column-table', true],
  ] as const)('passes the %s grid styling and fixed layout to the Nuxt table wrapper', (_, source, grid, grouped) => {
    const classes = source.match(/<ProductionTable\s[^>]*\sclass="([^"]+)"/)?.[1];
    expect(classes?.split(/\s+/)).toContain(grid);
    const wrapper = mount(ProductionTable, {
      props: { data: [], grouped },
      attrs: { class: classes },
      global: { stubs: nuxtPilotStubs },
    });
    expect(wrapper.getComponent(nuxtPilotStubs.UTable).classes()).toEqual(
      expect.arrayContaining([grid, '[&>table]:w-full', '[&>table]:table-fixed']),
    );
    wrapper.unmount();
  });

  it('removes unexplained row markers and only shows sales/production selection in batch mode', () => {
    expect(salesSource).not.toContain('<RowMarkerCell');
    expect(procurementSource).not.toContain('<RowMarkerCell');
    expect(procurementSource).not.toContain('type="selection"');
    // Nuxt UI 版: 勾选列只在 salesBatchMode 下进列定义
    expect(salesSource).toContain("salesBatchMode.value && { id: 'select' }");
    expect(productionSource).toContain('v-if="productionBatchMode" type="selection"');
    expect(batchesSource).not.toContain('type="selection"');
  });

  it('keeps the procurement fixed columns sortable/filterable without adding bulk controls', () => {
    // Nuxt UI 版: 列定义在 purchaseTableColumns, 排序白名单在 purchaseSortColumns
    const { zh } = useT();
    expect(procurementSource).toContain("purchaseTableColumn('orderNumber', 'procurement.orders_list.label_fbcefbb4c11a', 170)");
    expect(zh('procurement.orders_list.label_fbcefbb4c11a')).toBe('订单编号');
    expect(procurementSource).toMatch(/purchaseSortColumns = \[[^\]]*'orderNumber'[^\]]*'orderDate'/);
    expect(procurementSource).toMatch(/purchaseType: purchaseTypeColumnFilters/);
    expect(procurementSource).toContain("purchaseTableColumn('orderDate',");
    // PROTO-DEMO-PO-TAX: totalAmount 是未税总额, 列名照实写 (原「总金额」看不出含不含税)。
    expect(procurementSource).toContain("purchaseTableColumn('totalAmount', 'procurement.orders_list.label_5443cff8d7ae'");
    expect(zh('procurement.orders_list.label_5443cff8d7ae')).toBe('未税总额');
    expect(procurementSource).toMatch(/status: purchaseStatusColumnFilters\.value/);
  });
});

function readSource(relativePath: string): string {
  return readFileSync(new URL(relativePath, import.meta.url), 'utf8');
}
