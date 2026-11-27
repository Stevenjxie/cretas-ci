import type { TourAction } from './model';
import { activateReadOnlyFocus, findMarker } from './target';

function editableInput(target: HTMLElement): HTMLInputElement | HTMLTextAreaElement | undefined {
  const input = target.matches('input, textarea') ? target as HTMLInputElement | HTMLTextAreaElement
    : target.querySelector<HTMLInputElement | HTMLTextAreaElement>('input, textarea');
  return input && !input.disabled && !input.readOnly ? input : undefined;
}

export function actionText(target: HTMLElement, action: Extract<TourAction, { type: 'type' }>): string {
  const source = action.from && findMarker(target.ownerDocument, action.from);
  return (source ? source.textContent?.trim() : undefined) || action.text;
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
    const date = new Date(input.value + 'T00:00:00Z');
    if (!Number.isFinite(date.getTime())) return;
    date.setUTCDate(date.getUTCDate() + 1);
    input.value = date.toISOString().slice(0, 10);
    input.dispatchEvent(new Event('input', { bubbles: true }));
    input.dispatchEvent(new Event('change', { bubbles: true }));
  } else if (action.type === 'scroll') {
    target.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'nearest' });
  } else if (action.type === 'hover') {
    const rect = target.getBoundingClientRect();
    const clientX = rect.left + rect.width / 2;
    const clientY = rect.top + rect.height / 2;
    const hit = target.ownerDocument.elementFromPoint(clientX, clientY);
    const surface = hit && target.contains(hit) ? hit : target;
    const position = { bubbles: true, clientX, clientY };
    // Chart renderers subscribe to pointermove in browsers with Pointer Events.
    surface.dispatchEvent(new PointerEvent('pointermove', { ...position, pointerType: 'mouse', isPrimary: true }));
    surface.dispatchEvent(new MouseEvent('mousemove', position));
    // Canvas charts can also resolve the simulated cursor through their chart API.
    target.dispatchEvent(new Event('tour-hover'));
  }
}
