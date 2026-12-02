import { DEFAULT_READING_SPEED, type ReadingSpeed } from './timing';

export type TourAction =
  | { type: 'click' | 'hover' | 'scroll' }
  | { type: 'type'; text: string; from?: string; prefixLength?: number }
  | { type: 'select'; nextDate?: boolean };

export interface TourStep {
  id: string;
  route: string;
  query?: Readonly<Record<string, string>>;
  anchor: string;
  focus?: string;
  highlightWith?: string;
  bubbleSide?: 'left' | 'right';
  requiresData?: boolean;
  dataAnchor?: string;
  scene?: string;
  kind: 'read' | 'transition';
  inspectData?: boolean;
  title: string;
  bubble: string;
  holdSeconds?: number;
  action?: TourAction;
  isolateTarget?: boolean;
}

export type PlaybackMode = 'auto' | 'manual';
export interface Progress {
  id: string;
  mode: PlaybackMode;
  speed: ReadingSpeed;
  paused: boolean;
  returnTo: string;
  scrollTop: number;
}

export function easeInOutCubic(t: number): number {
  return t < 0.5 ? 4 * t ** 3 : 1 - (-2 * t + 2) ** 3 / 2;
}

export function nextIndex(index: number, direction: -1 | 1, steps: readonly TourStep[], denied: ReadonlySet<string>): number | undefined {
  for (let candidate = index + direction; candidate >= 0 && candidate < steps.length; candidate += direction) {
    if (!denied.has(steps[candidate].id)) return candidate;
  }
}

export function selection(index: number, steps: readonly TourStep[], denied: ReadonlySet<string>): number | undefined {
  const step = steps[index];
  return step && !denied.has(step.id) ? index : undefined;
}

export function restoreProgress(raw: string | null, steps: readonly TourStep[]): Progress | undefined {
  try {
    const state: Partial<Progress> | null = JSON.parse(raw ?? 'null');
    if (!state || !steps.some(step => step.id === state.id)) return;
    return {
      id: state.id!,
      mode: state.mode === 'manual' ? 'manual' : 'auto',
      speed: state.speed === 'slow' || state.speed === 'fast' ? state.speed : DEFAULT_READING_SPEED,
      paused: state.paused === true,
      returnTo: typeof state.returnTo === 'string' && /^\/(?![\/\\])/.test(state.returnTo) && !/^\/demo-tour(?:[/?#]|$)/.test(state.returnTo)
        ? state.returnTo : '/dashboard',
      scrollTop: typeof state.scrollTop === 'number' && Number.isFinite(state.scrollTop) ? Math.max(0, state.scrollTop) : 0,
    };
  } catch {
    return undefined;
  }
}
