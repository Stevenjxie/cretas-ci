import { translateUnitLabel } from '@/i18n/unitLabels';
import { displayUnit } from './unitPricing';

/**
 * UI labels only. 个/只/件 use unit/head/item in English and unità/capo/articolo
 * in Italian. 只 counts animals, while 个 is a generic count and 件 counts items.
 * Pass an existing display label when a view already has its own label convention.
 */
export function localizedUnit(value: unknown, existingLabel?: string): string {
  const label = displayUnit(value);
  return translateUnitLabel(label, existingLabel ?? label, existingLabel ?? String(value ?? ''));
}
