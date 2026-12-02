import { restoreProgress, type Progress, type TourStep } from './model';

const progressKey = 'cretas:customer-tour:v1';
const originKey = 'cretas:customer-tour-origin:v1';

function read(key: string): string | null {
  try { return sessionStorage.getItem(key); } catch { return null; }
}

function write(key: string, value?: unknown): void {
  try {
    if (value === undefined) sessionStorage.removeItem(key);
    else sessionStorage.setItem(key, JSON.stringify(value));
  } catch { /* Playback is usable when browser storage is disabled. */ }
}

export function rememberTourOrigin(returnTo: string, scrollTop: number): void {
  write(progressKey);
  write(originKey, { returnTo, scrollTop });
}

export function loadTourProgress(steps: readonly TourStep[]): Progress | undefined {
  return restoreProgress(read(progressKey), steps);
}

export function takeTourOrigin(first: TourStep): Pick<Progress, 'returnTo' | 'scrollTop'> {
  let saved: unknown;
  try { saved = JSON.parse(read(originKey) ?? 'null'); } catch { saved = null; }
  write(originKey);
  return restoreProgress(JSON.stringify({ ...(saved && typeof saved === 'object' ? saved : {}), id: first.id }), [first])!;
}

export function saveTourProgress(progress: Progress): void { write(progressKey, progress); }
export function clearTourProgress(): void { write(progressKey); write(originKey); }
