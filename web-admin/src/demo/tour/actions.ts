import { toDateString } from '@/utils/dateFormat';
import type { TourAction } from './model';
import { activateReadOnlyFocus, findMarker } from './target';

function editableInput(target: HTMLElement): HTMLInputElement | HTMLTextAreaElement | undefined {
  const input = target.matches('input, textarea') ? target as HTMLInputElement | HTMLTextAreaElement
    : target.querySelector<HTMLInputElement | HTMLTextAreaElement>('input, textarea');
  return input && !input.disabled && !input.readOnly ? input : undefined;
}

export function actionText(target: HTMLElement, action: Extract<TourAction, { type: 'type' }>): string {
  const source = action.from && findMarker(target.ownerDocument, action.from);
  const text = (source ? source.textContent?.trim() : undefined) || action.text;
  return action.prefixLength === undefined ? text : [...text].slice(0, action.prefixLength).join('');
}

export function setTourInput(target: HTMLElement, value: string): void {
  const input = editableInput(target);
  const marker = target.closest<HTMLElement>('[data-tour]');
  if (!input || marker?.dataset.tourAction !== 'type') return;
  input.focus({ preventScroll: true });
  input.value = value;
  input.dispatchEvent(new Event('input', { bubbles: true }));
}

export function executeTourAction(target: HTMLElement, action: TourAction | undefined): void {
  if (!action) return;
  if (action.type === 'click' || (action.type === 'select' && !action.nextDate)) {
    activateReadOnlyFocus(target);
  } else if (action.type === 'select' && action.nextDate) {
    const input = editableInput(target);
    if (!input?.matches('input[type="date"]') || target.closest<HTMLElement>('[data-tour]')?.dataset.tourAction !== 'select') return;
    const date = new Date(input.value + 'T12:00:00');
    if (!Number.isFinite(date.getTime())) return;
    date.setDate(date.getDate() + 1);
    input.value = toDateString(date);
    input.dispatchEvent(new Event('input', { bubbles: true }));
    input.dispatchEvent(new Event('change', { bubbles: true }));
  } else if (action.type === 'scroll') {
    target.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'nearest' });
  } else if (action.type === 'hover') {
    target.dispatchEvent(new Event('tour-hover'));
  }
}
