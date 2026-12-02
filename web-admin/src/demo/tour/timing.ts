// Playback uses wall-clock milliseconds. Reading speed only affects the reading hold.
export const readingSecondsPerCharacter = { slow: 0.35, medium: 0.25, fast: 0.18 } as const;
export type ReadingSpeed = keyof typeof readingSecondsPerCharacter;
export const DEFAULT_READING_SPEED: ReadingSpeed = 'medium';
export const ANCHOR_TIMEOUT = 8000;
export const ANCHOR_POLL_MS = 50;
export const BEFORE_PRESS_MS = 1500;
export const PRESS_FEEDBACK_MS = 550;
export const PRESS_COMMIT_MS = 220;
export const CURSOR_PRESS_MS = 420;
export const CURSOR_FADE_MS = 180;
const MOVE_MIN_MS = 2000;
const MOVE_MAX_MS = 3500;
const MOVE_MS_PER_PIXEL = 2.1;
const TRANSITION_SECONDS = 2.5;
const TYPE_MIN_MS = 80;
const TYPE_MAX_MS = 120;

export function movementMs(pixels: number): number {
  return Math.min(MOVE_MAX_MS, MOVE_MIN_MS + pixels * MOVE_MS_PER_PIXEL);
}

// Count the visible localized copy, including punctuation, excluding whitespace.
export function bubbleLength(bubble: string): number {
  return [...bubble.replace(/\s/g, '')].length;
}

export function holdMs(
  step: { kind: 'read' | 'transition'; inspectData?: boolean; holdSeconds?: number },
  bubble: string,
  speed: ReadingSpeed,
): number {
  if (step.holdSeconds !== undefined) return step.holdSeconds * 1000;
  if (step.kind === 'transition') return TRANSITION_SECONDS * 1000;
  const reading = Math.min(15, Math.max(5, 3 + bubbleLength(bubble) * readingSecondsPerCharacter[speed]));
  return Math.round((reading + (step.inspectData ? 2 : 0)) * 1000);
}

export function characterDelayMs(index: number): number {
  // A small repeatable variation keeps a recording natural and testable.
  return TYPE_MIN_MS + (index * 17) % (TYPE_MAX_MS - TYPE_MIN_MS + 1);
}
