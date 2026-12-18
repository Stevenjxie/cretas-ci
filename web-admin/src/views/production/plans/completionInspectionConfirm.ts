export const INSPECTION_CONFIRM_CODE = 'COMPLETION_UNINSPECTED_CONFIRM_REQUIRED';
export async function goToPendingInspections(
  push: (path: string) => Promise<unknown>, ids: unknown, closeSettlement: () => void,
): Promise<void> {
  const id = Array.isArray(ids) ? ids[0] : undefined;
  const failure = await push(id != null ? `/quality/inspections?batchId=${encodeURIComponent(String(id))}` : '/quality/inspections');
  // The cached plans page keeps its teleported dialog alive across routes.
  if (!failure) closeSettlement();
}

type RequestFailure = { status?: number; code?: string; message?: string; data?: unknown };

/** Retry only the explicit server warning, preserving the original request body. */
export async function submitWithInspectionConfirmation<T>(
  payload: Record<string, unknown>,
  submit: (body: Record<string, unknown>) => Promise<T>,
  confirm: (message: string) => Promise<unknown>,
  inspectFirst: (ids: unknown) => void | Promise<void>,
): Promise<T | undefined> {
  try {
    return await submit(payload);
  } catch (error) {
    const failure = error as RequestFailure;
    const data = failure?.data;
    if (failure?.status !== 409 || !data || typeof data !== 'object'
      || !('requiresConfirmation' in data) || data.requiresConfirmation !== true) throw error;
    try {
      await confirm(failure.message || '');
    } catch (action) {
      if (action === 'cancel') {
        await inspectFirst('productionBatchIds' in data ? data.productionBatchIds : []);
        return undefined;
      }
      if (action === 'close') return undefined;
      throw action;
    }
    return submit({ ...payload, confirmUninspected: true });
  }
}
