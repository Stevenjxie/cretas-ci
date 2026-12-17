export const INSPECTION_CONFIRM_CODE = 'COMPLETION_UNINSPECTED_CONFIRM_REQUIRED';
export function goToPendingInspections(push: (path: string) => unknown): void {
  void push('/quality/release');
}

type RequestFailure = { status?: number; code?: string; message?: string; data?: unknown };

/** Retry only the explicit server warning, preserving the original request body. */
export async function submitWithInspectionConfirmation<T>(
  payload: Record<string, unknown>,
  submit: (body: Record<string, unknown>) => Promise<T>,
  confirm: (message: string) => Promise<unknown>,
  inspectFirst: () => void,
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
      if (action === 'cancel') { inspectFirst(); return undefined; }
      if (action === 'close') return undefined;
      throw action;
    }
    return submit({ ...payload, confirmUninspected: true });
  }
}
