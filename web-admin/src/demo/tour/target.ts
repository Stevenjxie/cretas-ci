import { ANCHOR_TIMEOUT, easeInOutCubic } from './model';

export type TargetResult = { kind: 'ready'; element: HTMLElement }
  | { kind: 'denied' | 'route' | 'missing' | 'cancelled' }
  | { kind: 'api'; status: string };

export function inspectTarget(frame: HTMLIFrameElement | undefined, path: string, anchor: string): TargetResult | undefined {
  const doc = frame?.contentDocument;
  const state = doc?.documentElement.dataset;
  if (state?.tourRouteError) return { kind: 'route' };
  if (state?.tourApiError) return { kind: 'api', status: state.tourApiError };
  if (state?.tourRoute && state.tourRoute !== path) {
    return { kind: ['/403', '/404', '/login', '/mobile-only'].includes(state.tourRoute) ? 'denied' : 'route' };
  }
  if (state?.tourRoute !== path || !doc) return;
  const element = doc.querySelector<HTMLElement>(`[data-tour="${CSS.escape(anchor)}"]`);
  if (!element) return;
  const rect = element.getBoundingClientRect();
  if (rect.width > 0 && rect.height > 0) return { kind: 'ready', element };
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

export function measureHighlight(element: HTMLElement, frame: HTMLIFrameElement): Highlight | undefined {
  const viewport = frame.getBoundingClientRect();
  const rect = element.getBoundingClientRect();
  const left = clamp(rect.left - 4, 4, viewport.width - 4);
  const top = clamp(rect.top - 4, 4, viewport.height - 4);
  const right = clamp(rect.right + 4, left, viewport.width - 4);
  // A long panel would leave no room for the bubble or useful focus on its heading.
  const targetBottom = rect.height > viewport.height * 0.75
    ? Math.min(rect.bottom, rect.top + Math.min(260, viewport.height / 2))
    : rect.bottom;
  const bottom = clamp(targetBottom + 4, top, viewport.height - 4);
  if (right <= left || bottom <= top) return;
  return { x: viewport.left + left, y: viewport.top + top, width: right - left, height: bottom - top };
}

export function pointerDuration(from: Point, to: Point): number {
  return clamp(600 + Math.hypot(to.x - from.x, to.y - from.y) * 0.9, 600, 1500);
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
