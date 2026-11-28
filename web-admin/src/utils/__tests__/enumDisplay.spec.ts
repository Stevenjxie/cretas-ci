import { describe, expect, it } from 'vitest';
import { approvalNodeLabel, enumLabel } from '../enumDisplay';

describe('enumLabel', () => {
  it('translates shared status and payment codes', () => {
    expect(enumLabel('FINANCE_APPROVED')).toBe('财务已审核');
    expect(enumLabel('BANK_TRANSFER')).toBe('银行转账');
  });

  it('never exposes an unknown enum as bare English', () => {
    expect(enumLabel('NEW_REMOTE_CODE')).toBe('未知状态（NEW_REMOTE_CODE）');
  });
});


describe('approvalNodeLabel (B523)', () => {
  it('translates a role-code label or node id instead of showing English', () => {
    expect(approvalNodeLabel('quality_manager', 'quality_manager')).toBe('质量主管');
    expect(approvalNodeLabel(null, 'quality_manager')).toBe('质量主管');
    expect(approvalNodeLabel('', 'FINANCE_MANAGER')).toBe('财务主管');
  });

  it('keeps a configured Chinese label', () => {
    expect(approvalNodeLabel('质检主管复核', 'quality_manager')).toBe('质检主管复核');
  });

  it('falls back to 待审批 for an untranslatable code, never the raw code', () => {
    expect(approvalNodeLabel('node_3', 'node_3')).toBe('待审批');
    expect(approvalNodeLabel(null, null)).toBe('待审批');
  });
});
