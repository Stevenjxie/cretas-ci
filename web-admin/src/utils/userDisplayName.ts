import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

/** Older responses can carry a formatted ID in a display-name field. */
export function userDisplayName(value: unknown): string {
  const name = typeof value === 'string' ? value.trim() : '';
  return name && !/^(?:用户\s*)?#?\s*\d+$/.test(name) ? name : t('common.userDisplay.unknown');
}
