import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

export type PlanStatusTone = 'pending' | 'in-progress' | 'completed' | 'cancelled' | 'exception' | 'default';

export function normalizePlanStatus(status: string | null | undefined): string {
  return String(status || '').toUpperCase();
}

export function planStatusTone(status: string | null | undefined): PlanStatusTone {
  const normalized = normalizePlanStatus(status);
  if (normalized === 'PLANNED' || normalized === 'PENDING') return 'pending';
  if (normalized === 'IN_PROGRESS') return 'in-progress';
  if (normalized === 'COMPLETED') return 'completed';
  if (normalized === 'CANCELLED') return 'cancelled';
  if (normalized === 'EXCEPTION' || normalized === 'ABNORMAL' || normalized === 'FAILED') return 'exception';
  return 'default';
}

export function planRowClassNameByStatus(status: string | null | undefined): string {
  const tone = planStatusTone(status);
  return tone === 'default' ? '' : `plan-row-${tone}`;
}

export function planStatusClass(status: string | null | undefined): string {
  return `plan-status-${planStatusTone(status)}`;
}

export function getPlanStatusType(status: string | null | undefined): string {
  const tone = planStatusTone(status);
  const map: Record<PlanStatusTone, string> = {
    pending: 'warning',
    'in-progress': 'warning',
    completed: 'success',
    cancelled: 'danger',
    exception: 'danger',
    default: 'info',
  };
  return map[tone];
}

export function getPlanStatusText(status: string | null | undefined): string {
  const normalized = normalizePlanStatus(status);
  const map: Record<string, string> = {
    get PLANNED() { return t('production.statusvisuals.planned_637da5612300'); },
    get PENDING() { return t('production.statusvisuals.pending_6707de42c29d'); },
    get PREPARED() { return t('production.statusvisuals.prepared_2a2fd29bd27a'); },
    get IN_PROGRESS() { return t('production.statusvisuals.in_progress_dc9591e56d50'); },
    get COMPLETED() { return t('production.statusvisuals.completed_f28461bb49c8'); },
    get CANCELLED() { return t('production.statusvisuals.cancelled_a37778f17c5f'); },
    get EXCEPTION() { return t('production.statusvisuals.exception_428fb8bfeecf'); },
    get ABNORMAL() { return t('production.statusvisuals.abnormal_428fb8bfeecf'); },
    get FAILED() { return t('production.statusvisuals.failed_428fb8bfeecf'); },
    get PAUSED() { return t('production.statusvisuals.paused_8d12fc0d4eb2'); },
  };
  return map[normalized] || String(status || '');
}
