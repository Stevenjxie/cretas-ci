import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import type { WorkProcessOutputMaterialKind } from '@/api/processProduction';

export const WORK_PROCESS_OUTPUT_KIND_OPTIONS = [
  { get label() { return t('production.work_processes_workprocessoutputkind.text_5511559d098e'); }, value: 'SEMI_FINISHED' },
  { get label() { return t('production.work_processes_workprocessoutputkind.text_6e0618e35160'); }, value: 'FINISHED_GOOD' },
] as const;

export function normalizeOutputMaterialKind(
  value?: string | null,
): WorkProcessOutputMaterialKind {
  return value === 'FINISHED_GOOD' ? 'FINISHED_GOOD' : 'SEMI_FINISHED';
}

export function usesSemiFinishedCode(kind: WorkProcessOutputMaterialKind): boolean {
  return kind === 'SEMI_FINISHED';
}
