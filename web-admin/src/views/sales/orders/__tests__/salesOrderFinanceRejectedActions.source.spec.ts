import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

const source = readFileSync(resolve(__dirname, '../list.vue'), 'utf8');

describe('finance-rejected sales order actions', () => {
  it('exposes edit and delete for finance-rejected orders', () => {
    expect(source).toContain("['DRAFT', 'FINANCE_REJECTED'].includes(status)");
    expect(source).toContain("const BATCH_DELETE_STATUSES = ['DRAFT', 'FINANCE_REJECTED'];");
  });

  it('keeps the existing finance-rejected resubmit action wired', () => {
    expect(source).toContain("status || '').toUpperCase() === 'FINANCE_REJECTED'");
    expect(source).toContain("handleAction(String(row.id), 'resubmit')");
  });
});
