import { describe, expect, it } from 'vitest';
import { tradeCsv, type FeeDetail } from '../tradeCsv';

describe('fee export', () => {
  const fee: FeeDetail = {
    feeNumber: '=1+2', amount: '10.01', status: 'ALLOCATED',
    lines: [{ batchNumber: 'A,"1"', netKg: '3', allocated: '10.01' }],
  };
  const t = (key: string) => key;

  it('preserves decimal text and quotes spreadsheet input', () => {
    expect(tradeCsv(fee, t)).toContain(`"'=1+2","10.01","trade.ALLOCATED","A,""1""","3","10.01"`);
  });

  it('keeps masked amounts hidden and unknown weights unallocated', () => {
    const masked = { ...fee, amount: null, lines: [{ batchNumber: 'B', netKg: null, allocated: null }] };
    expect(tradeCsv(masked, t).match(/trade.masked/g)).toHaveLength(2);
    const blocked = tradeCsv({ ...masked, status: 'CANNOT_ALLOCATE' }, t);
    expect(blocked).toContain('"trade.CANNOT_ALLOCATE","B","trade.unknown",""');
    expect(blocked).not.toContain('10.01');
  });
});
