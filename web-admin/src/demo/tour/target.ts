import { easeInOutCubic, type TourStep } from './model';
import { ANCHOR_POLL_MS, ANCHOR_TIMEOUT, movementMs } from './timing';

export type TargetResult = { kind: 'ready'; element: HTMLElement; focus: HTMLElement }
  | { kind: 'denied' | 'no-data' | 'route' | 'missing' | 'cancelled' }
  | { kind: 'api'; status: string };

const visible = (element: HTMLElement) => {
  const rect = element.getBoundingClientRect();
  return rect.width > 0 && rect.height > 0 && getComputedStyle(element).visibility === 'visible';
};

export function findMarker(root: ParentNode, marker: string): HTMLElement | undefined {
  return Array.from(root.querySelectorAll<HTMLElement>('[data-tour]')).find(element =>
    element.dataset.tour === marker && visible(element) &&
    (!element.dataset.tourAction || !element.closest(':disabled, [aria-disabled="true"]')));
}

export function resolveFocus(anchor: HTMLElement, focus?: string): HTMLElement | undefined {
  if (focus) return anchor.dataset.tour === focus ? anchor : findMarker(anchor, focus);
  return Array.from(anchor.querySelectorAll<HTMLElement>('button:not(:disabled), a[href], input:not(:disabled), textarea:not(:disabled), select:not(:disabled), [role="tab"]')).find(visible)
    ?? Array.from(anchor.querySelectorAll<HTMLElement>('*')).find(element =>
      Array.from(element.childNodes).some(node => node.nodeType === Node.TEXT_NODE && node.textContent?.trim()) && visible(element))
    ?? (anchor.children.length === 0 && anchor.textContent?.trim() && visible(anchor) ? anchor : undefined);
}

function matchesRoute(pattern: string, path: string): boolean {
  const parts = pattern.split('/');
  const actual = path.split('/');
  return parts.length === actual.length && parts.every((part, index) =>
    part.startsWith(':') ? Boolean(actual[index]) : part === actual[index]);
}

export function inspectTarget(frame: HTMLIFrameElement | undefined, step: Pick<TourStep, 'route' | 'anchor' | 'focus' | 'requiresData' | 'dataAnchor'>): TargetResult | undefined {
  const { route: path, anchor } = step;
  const doc = frame?.contentDocument;
  const state = doc?.documentElement?.dataset;
  if (state?.tourRouteError) return { kind: 'route' };
  if (state?.tourApiError) return { kind: 'api', status: state.tourApiError };
  if (state?.tourRoute && !matchesRoute(path, state.tourRoute)) {
    return { kind: ['/403', '/404', '/login', '/mobile-only'].includes(state.tourRoute) ? 'denied' : 'route' };
  }
  if (!state?.tourRoute || !doc) return;
  const element = findMarker(doc, anchor);
  const dataState = (step.dataAnchor ? findMarker(doc, step.dataAnchor) : element)?.dataset.tourData;
  if (step.requiresData && dataState !== 'ready') {
    if (dataState === 'empty') return { kind: 'no-data' };
    return;
  }
  if (!element) return;
  const marked = resolveFocus(element, step.focus);
  const focus = marked?.dataset.tourControl === 'input' && !marked.matches('input, textarea')
    ? marked.querySelector<HTMLElement>('input, textarea') ?? undefined : marked;
  if (focus) return { kind: 'ready', element, focus };
}

export function activateReadOnlyFocus(focus: HTMLElement): void {
  if (focus.dataset.tourAction === 'click' || focus.dataset.tourAction === 'select') {
    const control = focus.closest<HTMLElement>('button, summary, [role="tab"], [role="option"], [role="button"]')
      ?? focus.querySelector<HTMLElement>('button, [role="combobox"]');
    if (!control || control.matches(':disabled, [aria-disabled="true"]')) return;
    if (control.role === 'tab') control.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
    control.click();
    return;
  }
  const tab = focus.closest<HTMLElement>('[role="tab"]');
  if (focus.dataset.tourAction === 'read-only-tab' && tab?.getAttribute('aria-disabled') !== 'true') {
    tab?.click();
  }
}

/**
 * True once the preview document has resolved the step's own route (or reported that it cannot).
 * A step entered by the previous step's click waits here while the detail route and its data
 * load, so the anchor clock does not start on the list page the frame is still showing.
 */
export function frameAt(frame: HTMLIFrameElement | undefined, route: string): boolean {
  const state = frame?.contentDocument?.documentElement?.dataset;
  return Boolean(state?.tourRouteError || (state?.tourRoute && matchesRoute(route, state.tourRoute)));
}

/** No marked region is loading and the preview has no request in flight. */
export function tourPageSettled(doc: Document): boolean {
  return !Number(doc.documentElement.dataset.tourPending) && !doc.querySelector('[data-tour-data="loading"]');
}

/**
 * Whether the element is inside every scrolling ancestor and the frame viewport. A target
 * larger than the clip area only needs to fill it.
 */
export function inView(element: HTMLElement): boolean {
  const doc = element.ownerDocument;
  const win = doc.defaultView;
  if (!win) return true;
  const rect = element.getBoundingClientRect();
  const clip = { left: 0, top: 0, right: win.innerWidth, bottom: win.innerHeight };
  for (let parent = element.parentElement; parent && parent !== doc.body && parent !== doc.documentElement; parent = parent.parentElement) {
    const style = win.getComputedStyle(parent);
    if (style.overflowX === 'visible' && style.overflowY === 'visible') continue;
    const box = parent.getBoundingClientRect();
    clip.left = Math.max(clip.left, box.left);
    clip.top = Math.max(clip.top, box.top);
    clip.right = Math.min(clip.right, box.right);
    clip.bottom = Math.min(clip.bottom, box.bottom);
  }
  const slack = 2;
  const width = Math.min(rect.right, clip.right) - Math.max(rect.left, clip.left);
  const height = Math.min(rect.bottom, clip.bottom) - Math.max(rect.top, clip.top);
  return width >= Math.min(rect.width, clip.right - clip.left) - slack
    && height >= Math.min(rect.height, clip.bottom - clip.top) - slack;
}

/** Scroll every nested container (and the frame) so the element is on screen; true if it was moved. */
export function revealInView(element: HTMLElement): boolean {
  if (inView(element)) return false;
  element.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
  return true;
}

export interface BootWait { ready: () => boolean; timeout: number }

export function waitForTarget(
  inspect: () => TargetResult | undefined,
  signal: AbortSignal,
  timeout = ANCHOR_TIMEOUT,
  boot?: BootWait,
): Promise<TargetResult> {
  return new Promise(resolve => {
    // With a boot wait, the anchor clock only starts once the frame has resolved a route.
    let deadline = Date.now() + (boot ? boot.timeout : timeout);
    let booted = !boot;
    let timer: ReturnType<typeof setTimeout>;
    const finish = (result: TargetResult) => {
      clearTimeout(timer);
      signal.removeEventListener('abort', cancel);
      resolve(result);
    };
    const cancel = () => finish({ kind: 'cancelled' });
    const poll = () => {
      const result = inspect();
      if (result) return finish(result);
      if (!booted && boot?.ready()) {
        booted = true;
        deadline = Date.now() + timeout;
      }
      if (Date.now() >= deadline) finish({ kind: 'missing' });
      else timer = setTimeout(poll, Math.min(ANCHOR_POLL_MS, deadline - Date.now()));
    };
    if (signal.aborted) return cancel();
    signal.addEventListener('abort', cancel, { once: true });
    poll();
  });
}

export interface Point { x: number; y: number }
export interface Highlight extends Point { width: number; height: number }
export type BubbleSide = 'top' | 'bottom' | 'left' | 'right';

const clamp = (value: number, min: number, max: number) => Math.min(Math.max(value, min), Math.max(min, max));

export function measureFocus(element: HTMLElement, frame: HTMLIFrameElement): Highlight {
  const viewport = frame.getBoundingClientRect();
  const rect = element.getBoundingClientRect();
  return { x: viewport.left + rect.left, y: viewport.top + rect.top, width: rect.width, height: rect.height };
}

export function pointerDuration(from: Point, to: Point): number {
  return movementMs(Math.hypot(to.x - from.x, to.y - from.y));
}

export function pointerPosition(from: Point, to: Point, fraction: number): Point {
  const t = easeInOutCubic(fraction);
  const arc = Math.min(72, Math.hypot(to.x - from.x, to.y - from.y) * 0.16) * 4 * t * (1 - t);
  return { x: from.x + (to.x - from.x) * t, y: from.y + (to.y - from.y) * t - arc };
}

export function placeBubble(target: Highlight, bubble: DOMRect, area: DOMRect, preferred?: 'left' | 'right'): Point & { side: BubbleSide } {
  const gap = 14;
  const xCenter = target.x + (target.width - bubble.width) / 2;
  const yCenter = target.y + (target.height - bubble.height) / 2;
  const options: Array<{ side: BubbleSide; room: number; x: number; y: number }> = [
    { side: 'bottom', room: area.bottom - target.y - target.height - bubble.height, x: xCenter, y: target.y + target.height + gap },
    { side: 'top', room: target.y - area.top - bubble.height, x: xCenter, y: target.y - bubble.height - gap },
    { side: 'right', room: area.right - target.x - target.width - bubble.width, x: target.x + target.width + gap, y: yCenter },
    { side: 'left', room: target.x - area.left - bubble.width, x: target.x - bubble.width - gap, y: yCenter },
  ];
  const fits = (option: typeof options[number]) => option.room >= gap * 2;
  const sideOptions = options.filter(option => option.side === 'left' || option.side === 'right');
  const chosen = (preferred ? sideOptions.find(option => option.side === preferred && fits(option)) ?? sideOptions.find(fits) : undefined)
    ?? options.find(fits)
    ?? options.reduce((best, option) => option.room > best.room ? option : best);
  return {
    side: chosen.side,
    x: clamp(chosen.x, area.left + 8, area.right - bubble.width - 8),
    y: clamp(chosen.y, area.top + 8, area.bottom - bubble.height - 8),
  };
}
