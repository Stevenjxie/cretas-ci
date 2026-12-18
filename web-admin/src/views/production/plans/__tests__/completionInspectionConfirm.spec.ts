import { describe, expect, it, vi } from 'vitest';
import { goToPendingInspections, submitWithInspectionConfirmation } from '../completionInspectionConfirm';

const warning = { status: 409, message: 'backend warning', data: { requiresConfirmation: true, productionBatchIds: [42, 43] } };
const payload = { idempotencyKey: 'same-key', confirm: true, quantity: 12 };
const inspectFirst = vi.fn();

describe('inspection confirmation on completion', () => {
  it('shows the server warning and retries the same request once after confirmation', async () => {
    const submit = vi.fn().mockRejectedValueOnce(warning).mockResolvedValueOnce('done');
    const confirm = vi.fn().mockResolvedValue('confirm');
    await expect(submitWithInspectionConfirmation(payload, submit, confirm, inspectFirst)).resolves.toBe('done');
    expect(confirm).toHaveBeenCalledWith('backend warning');
    expect(submit).toHaveBeenCalledTimes(2);
    expect(submit).toHaveBeenNthCalledWith(1, payload);
    expect(submit).toHaveBeenNthCalledWith(2, { ...payload, confirmUninspected: true });
  });
  it('does not retry when cancelled', async () => {
    const submit = vi.fn().mockRejectedValue(warning);
    inspectFirst.mockClear();
    await expect(submitWithInspectionConfirmation(payload, submit, vi.fn().mockRejectedValue('cancel'), inspectFirst)).resolves.toBeUndefined();
    expect(submit).toHaveBeenCalledTimes(1);
    expect(inspectFirst).toHaveBeenCalledOnce();
  });
  it('opens the existing inspection list when inspect first is selected', async () => {
    const close = vi.fn();
    const push = vi.fn().mockResolvedValue(undefined);
    const submit = vi.fn().mockRejectedValue(warning);
    await submitWithInspectionConfirmation(payload, submit, vi.fn().mockRejectedValue('cancel'), ids => goToPendingInspections(push, ids, close));
    expect(push).toHaveBeenCalledWith('/quality/inspections?batchId=42');
    expect(close).toHaveBeenCalledOnce();
    expect(submit).toHaveBeenCalledOnce();
  });
  it('keeps the settlement form open if the router blocks navigation', async () => {
    const close = vi.fn();
    const push = vi.fn().mockResolvedValue(new Error('navigation aborted'));
    await goToPendingInspections(push, [], close);
    expect(push).toHaveBeenCalledWith('/quality/inspections');
    expect(close).not.toHaveBeenCalled();
  });
  it('leaves the settlement form intact when just dismissing the warning', async () => {
    const navigate = vi.fn();
    const submit = vi.fn().mockRejectedValue(warning);
    await submitWithInspectionConfirmation(payload, submit, vi.fn().mockRejectedValue('close'), navigate);
    expect(submit).toHaveBeenCalledOnce();
    expect(navigate).not.toHaveBeenCalled();
  });
  it.each([{ status: 409, message: 'blocked', data: {} }, { status: 500, message: 'server error' }])(
    'passes other errors through without opening a dialog: $status', async failure => {
      const submit = vi.fn().mockRejectedValue(failure);
      const confirm = vi.fn();
      await expect(submitWithInspectionConfirmation(payload, submit, confirm, inspectFirst)).rejects.toBe(failure);
      expect(confirm).not.toHaveBeenCalled();
      expect(submit).toHaveBeenCalledTimes(1);
    },
  );
});
