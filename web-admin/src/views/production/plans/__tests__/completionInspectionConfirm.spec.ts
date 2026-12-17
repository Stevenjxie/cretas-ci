import { describe, expect, it, vi } from 'vitest';
import { submitWithInspectionConfirmation } from '../completionInspectionConfirm';

const warning = { status: 409, message: 'backend warning', data: { requiresConfirmation: true } };
const payload = { idempotencyKey: 'same-key', confirm: true, quantity: 12 };

describe('inspection confirmation on completion', () => {
  it('shows the server warning and retries the same request once after confirmation', async () => {
    const submit = vi.fn().mockRejectedValueOnce(warning).mockResolvedValueOnce('done');
    const confirm = vi.fn().mockResolvedValue('confirm');
    await expect(submitWithInspectionConfirmation(payload, submit, confirm)).resolves.toBe('done');
    expect(confirm).toHaveBeenCalledWith('backend warning');
    expect(submit).toHaveBeenCalledTimes(2);
    expect(submit).toHaveBeenNthCalledWith(1, payload);
    expect(submit).toHaveBeenNthCalledWith(2, { ...payload, confirmUninspected: true });
  });
  it('does not retry when cancelled', async () => {
    const submit = vi.fn().mockRejectedValue(warning);
    await expect(submitWithInspectionConfirmation(payload, submit, vi.fn().mockRejectedValue('cancel'))).resolves.toBeUndefined();
    expect(submit).toHaveBeenCalledTimes(1);
  });
  it.each([{ status: 409, message: 'blocked', data: {} }, { status: 500, message: 'server error' }])(
    'passes other errors through without opening a dialog: $status', async failure => {
      const submit = vi.fn().mockRejectedValue(failure);
      const confirm = vi.fn();
      await expect(submitWithInspectionConfirmation(payload, submit, confirm)).rejects.toBe(failure);
      expect(confirm).not.toHaveBeenCalled();
      expect(submit).toHaveBeenCalledTimes(1);
    },
  );
});
