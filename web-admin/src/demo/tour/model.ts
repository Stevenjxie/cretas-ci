export interface TourStep {
  id: string;
  route: string;
  query?: Readonly<Record<string, string>>;
  anchor: string;
  focus?: string;
  requiresData?: boolean;
  title: string;
  bubble: string;
  holdSeconds?: number;
  action?: 'click' | 'hover' | 'scroll' | 'none';
  isolateTarget?: boolean;
}

export type PlaybackMode = 'auto' | 'manual';
export type PlaybackSpeed = 0.75 | 1 | 1.5;
export interface Progress {
  id: string;
  mode: PlaybackMode;
  speed: PlaybackSpeed;
  paused: boolean;
  returnTo: string;
  scrollTop: number;
}

export const ANCHOR_TIMEOUT = 8000;
export const DEFAULT_HOLD_SECONDS = 5;
export const BEFORE_PRESS_MS = 800;
export const PRESS_FEEDBACK_MS = 550;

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
      speed: state.speed === 0.75 || state.speed === 1.5 ? state.speed : 1,
      paused: state.paused === true,
      returnTo: typeof state.returnTo === 'string' && /^\/(?![\/\\])/.test(state.returnTo) && !/^\/demo-tour(?:[/?#]|$)/.test(state.returnTo)
        ? state.returnTo : '/dashboard',
      scrollTop: typeof state.scrollTop === 'number' && Number.isFinite(state.scrollTop) ? Math.max(0, state.scrollTop) : 0,
    };
  } catch {
    return undefined;
  }
}
