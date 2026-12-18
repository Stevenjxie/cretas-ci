import { isValidDateValue } from '@/views/procurement/orders/orderEntryValidation';
import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const source = readFileSync(resolve(__dirname, '..', 'MergePurchaseDialog.vue'), 'utf8');

describe('采购订单日期输入契约', () => {
  it('提交前限制为四位年份并校验真实日历日期', () => {
    expect(source).toContain('import { isValidDateValue }');
    expect(source).toContain('!isValidDateValue(orderDateStr.value, true)');
    expect(source).toContain('!isValidDateValue(expectedDeliveryDate.value, false)');
    expect(source).toContain('min="0001-01-01" max="9999-12-31"');
  });
});

it('rejects long years and invalid dates on both purchase forms', () => {
  for (const date of ['123456-01-01', '2026-02-29', '0000-01-01', '2026-04-31']) {
    expect(isValidDateValue(date, false)).toBe(false);
  }
  expect(isValidDateValue('2024-02-29', true)).toBe(true);
  expect(isValidDateValue('', false)).toBe(true);
  expect(isValidDateValue('', true)).toBe(false);
  const list = readFileSync(resolve(__dirname, '../../../views/procurement/orders/list.vue'), 'utf8');
  expect(list).toContain('isValidDateValue(form.value.expectedDeliveryDate, false)');
  expect(list).toContain('min="0001-01-01" max="9999-12-31"');
});
