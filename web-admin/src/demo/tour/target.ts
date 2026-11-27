import { ANCHOR_TIMEOUT, easeInOutCubic, type TourStep } from './model';

export type TargetResult = { kind: 'ready'; element: HTMLElement; focus: HTMLElement }
  | { kind: 'denied' | 'no-data' | 'route' | 'missing' | 'cancelled' }
  | { kind: 'api'; status: string };

const visible = (element: HTMLElement) => {
  const rect = element.getBoundingClientRect();
  return rect.width > 0 && rect.height > 0 && getComputedStyle(element).visibility === 'visible';
};

function findMarker(root: ParentNode, marker: string): HTMLElement | undefined {
  return Array.from(root.querySelectorAll<HTMLElement>('[data-tour]')).find(element => element.dataset.tour === marker && visible(element));
}

export function resolveFocus(anchor: HTMLElement, focus?: string): HTMLElement | undefined {
  if (focus) return findMarker(anchor, focus);
  return Array.from(anchor.querySelectorAll<HTMLElement>('button:not(:disabled), a[href], input:not(:disabled), textarea:not(:disabled), select:not(:disabled), [role="tab"]')).find(visible)
    ?? Array.from(anchor.querySelectorAll<HTMLElement>('*')).find(element =>
      Array.from(element.childNodes).some(node => node.nodeType === Node.TEXT_NODE && node.textContent?.trim()) && visible(element))
    ?? (anchor.children.length === 0 && anchor.textContent?.trim() && visible(anchor) ? anchor : undefined);
}

export function inspectTarget(frame: HTMLIFrameElement | undefined, step: Pick<TourStep, 'route' | 'anchor' | 'focus' | 'requiresData'>): TargetResult | undefined {
  const { route: path, anchor } = step;
  const doc = frame?.contentDocument;
  const state = doc?.documentElement.dataset;
  if (state?.tourRouteError) return { kind: 'route' };
  if (state?.tourApiError) return { kind: 'api', status: state.tourApiError };
  if (state?.tourRoute && state.tourRoute !== path) {
    return { kind: ['/403', '/404', '/login', '/mobile-only'].includes(state.tourRoute) ? 'denied' : 'route' };
  }
  if (state?.tourRoute !== path || !doc) return;
  const element = findMarker(doc, anchor);
  if (!element) return;
  if (step.requiresData && element.dataset.tourData !== 'ready') {
    if (element.dataset.tourData === 'empty') return { kind: 'no-data' };
    return;
  }
  const focus = resolveFocus(element, step.focus);
  if (focus) return { kind: 'ready', element, focus };
}

export function activateReadOnlyFocus(focus: HTMLElement): void {
  const tab = focus.closest<HTMLElement>('[role="tab"]');
  if (focus.dataset.tourAction === 'read-only-tab' && tab?.getAttribute('aria-disabled') !== 'true') {
    tab?.click();
  }
}

export function waitForTarget(
  inspect: () => TargetResult | undefined,
  signal: AbortSignal,
  timeout = ANCHOR_TIMEOUT,
): Promise<TargetResult> {
  return new Promise(resolve => {
    const deadline = Date.now() + timeout;
    let timer: ReturnType<typeof setTimeout>;
    const finish = (result: TargetResult) => {
      clearTimeout(timer);
      signal.removeEventListener('abort', cancel);
      resolve(result);
    };
    const cancel = () => finish({ kind: 'cancelled' });
    const poll = () => {
      const result = inspect();
      if (result) finish(result);
      else if (Date.now() >= deadline) finish({ kind: 'missing' });
      else timer = setTimeout(poll, Math.min(50, deadline - Date.now()));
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

export function measureHighlight(element: HTMLElement, frame: HTMLIFrameElement, focus?: HTMLElement): Highlight | undefined {
  const viewport = frame.getBoundingClientRect();
  const rect = element.getBoundingClientRect();
  const left = clamp(rect.left - 4, 4, viewport.width - 4);
  const focusRect = focus?.getBoundingClientRect() ?? rect;
  const oversized = rect.height > viewport.height * 0.75;
  const top = clamp((oversized ? Math.max(rect.top, focusRect.top - 80) : rect.top) - 4, 4, viewport.height - 4);
  const right = clamp(rect.right + 4, left, viewport.width - 4);
  // A long panel would leave no room for the bubble or useful focus on its heading.
  const targetBottom = oversized
    ? Math.min(rect.bottom, Math.max(focusRect.bottom + 50, top + Math.min(240, viewport.height / 2)))
    : rect.bottom;
  const bottom = clamp(targetBottom + 4, top, viewport.height - 4);
  if (right <= left || bottom <= top) return;
  return { x: viewport.left + left, y: viewport.top + top, width: right - left, height: bottom - top };
}

export function measureFocus(element: HTMLElement, frame: HTMLIFrameElement): Highlight {
  const viewport = frame.getBoundingClientRect();
  const rect = element.getBoundingClientRect();
  return { x: viewport.left + rect.left, y: viewport.top + rect.top, width: rect.width, height: rect.height };
}

export function pointerDuration(from: Point, to: Point): number {
  return clamp(1200 + Math.hypot(to.x - from.x, to.y - from.y) * 2.1, 1200, 2500);
}

export function pointerPosition(from: Point, to: Point, fraction: number): Point {
  const t = easeInOutCubic(fraction);
  const arc = Math.min(72, Math.hypot(to.x - from.x, to.y - from.y) * 0.16) * 4 * t * (1 - t);
  return { x: from.x + (to.x - from.x) * t, y: from.y + (to.y - from.y) * t - arc };
}

export function placeBubble(target: Highlight, bubble: DOMRect, area: DOMRect): Point & { side: BubbleSide } {
  const gap = 14;
  const xCenter = target.x + (target.width - bubble.width) / 2;
  const yCenter = target.y + (target.height - bubble.height) / 2;
  const options: Array<{ side: BubbleSide; room: number; x: number; y: number }> = [
    { side: 'bottom', room: area.bottom - target.y - target.height - bubble.height, x: xCenter, y: target.y + target.height + gap },
    { side: 'top', room: target.y - area.top - bubble.height, x: xCenter, y: target.y - bubble.height - gap },
    { side: 'right', room: area.right - target.x - target.width - bubble.width, x: target.x + target.width + gap, y: yCenter },
    { side: 'left', room: target.x - area.left - bubble.width, x: target.x - bubble.width - gap, y: yCenter },
  ];
  const chosen = options.find(option => option.room >= gap * 2)
    ?? options.reduce((best, option) => option.room > best.room ? option : best);
  return {
    side: chosen.side,
    x: clamp(chosen.x, area.left + 8, area.right - bubble.width - 8),
    y: clamp(chosen.y, area.top + 8, area.bottom - bubble.height - 8),
  };
}
