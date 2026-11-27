import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue';
import { DEFAULT_HOLD_SECONDS, nextIndex, selection, type PlaybackMode, type PlaybackSpeed, type TourStep } from './model';
import { TOUR_FRAME_PARAM } from './frame';
import { loadTourProgress, saveTourProgress, takeTourOrigin } from './storage';
import { inspectTarget, measureHighlight, pointerDuration, pointerPosition, waitForTarget, type Highlight, type Point, type TargetResult } from './target';

export function useTourPlayer(steps: readonly TourStep[]) {
  const saved = loadTourProgress(steps);
  const origin = saved ?? takeTourOrigin(steps[0]);
  const index = ref(saved ? steps.findIndex(step => step.id === saved.id) : 0);
  const step = computed(() => steps[index.value]);
  const mode = ref<PlaybackMode>(saved?.mode ?? 'auto');
  const speed = ref<PlaybackSpeed>(saved?.speed ?? 1);
  const paused = ref(saved?.paused ?? false);
  const denied = ref<ReadonlySet<string>>(new Set());
  const previous = computed(() => nextIndex(index.value, -1, steps, denied.value));
  const next = computed(() => nextIndex(index.value, 1, steps, denied.value));
  const phase = ref<'loading' | 'playing' | 'error' | 'complete' | 'empty'>('loading');
  const failure = ref<TargetResult>();
  const highlight = ref<Highlight>();
  const cursor = ref<Point>();
  const arrived = ref(false);
  const frame = ref<HTMLIFrameElement>();
  const frameUrl = ref('');
  const frameKey = ref(0);
  const reduceMotion = ref(false);
  let run = new AbortController();
  let animation = 0;
  let target: HTMLElement | undefined;

  function stop(): void {
    run.abort();
    cancelAnimationFrame(animation);
  }

  function finish(): void {
    stop();
    target = undefined;
    highlight.value = undefined;
    cursor.value = undefined;
    frameUrl.value = '';
    phase.value = denied.value.size === steps.length ? 'empty' : 'complete';
  }

  function fail(result: TargetResult): void {
    stop();
    highlight.value = undefined;
    cursor.value = undefined;
    target = undefined;
    failure.value = result;
    phase.value = 'error';
  }

  function move(direction: -1 | 1, completeAtEnd = false): void {
    const destination = nextIndex(index.value, direction, steps, denied.value);
    if (destination !== undefined) void go(destination, false, direction);
    else if (completeAtEnd) finish();
  }

  function updateHighlight(): void {
    if (target && frame.value) highlight.value = measureHighlight(target, frame.value);
  }

  function play(element: HTMLElement, signal: AbortSignal): void {
    const frameElement = frame.value;
    if (!frameElement) return;
    const oversized = element.getBoundingClientRect().height > frameElement.clientHeight * 0.75;
    element.scrollIntoView({ behavior: 'instant', block: oversized ? 'start' : 'center', inline: 'nearest' });
    target = element;
    updateHighlight();
    const viewport = frameElement.getBoundingClientRect();
    const from = cursor.value ?? { x: viewport.left + viewport.width * 0.18, y: viewport.top + viewport.height * 0.28 };
    let elapsed = 0;
    let held = 0;
    let last = performance.now();
    phase.value = 'playing';
    cursor.value = from;

    const draw = (now: number) => {
      if (signal.aborted) return;
      const state = inspectTarget(frame.value, step.value.route, step.value.anchor);
      if (state?.kind === 'api' || state?.kind === 'route') return fail(state);
      if (state?.kind === 'denied') {
        markDenied();
        return move(1, true);
      }
      if (state?.kind === 'ready') target = state.element;
      updateHighlight();
      const dt = Math.max(0, now - last) * speed.value;
      last = now;
      const rect = highlight.value;
      if (rect) {
        const to = { x: rect.x + rect.width / 2, y: rect.y + rect.height / 2 };
        const fraction = reduceMotion.value ? 1 : Math.min(1, elapsed / pointerDuration(from, to));
        cursor.value = pointerPosition(from, to, fraction);
        if (fraction < 1) {
          elapsed += dt;
        } else if (!arrived.value) {
          arrived.value = true;
          // Present a pointer cue. Only scroll is applied to the underlying read-only page.
        } else if (mode.value === 'auto' && !paused.value) {
          held += dt;
          if (held >= (step.value.holdSeconds ?? DEFAULT_HOLD_SECONDS) * 1000) return move(1, true);
        }
      }
      animation = requestAnimationFrame(draw);
    };
    animation = requestAnimationFrame(draw);
  }

  function markDenied(): void {
    denied.value = new Set([...denied.value, step.value.id]);
  }

  async function go(destination: number, reload = false, direction: -1 | 1 = 1): Promise<void> {
    if (selection(destination, steps, denied.value) === undefined) return;
    stop();
    const controller = new AbortController();
    run = controller;
    index.value = destination;
    phase.value = 'loading';
    failure.value = undefined;
    highlight.value = undefined;
    arrived.value = false;
    target = undefined;
    const current = step.value;
    const query = new URLSearchParams({ ...current.query, [TOUR_FRAME_PARAM]: '1' });
    const url = `${current.route}?${query}`;
    if (reload || frameUrl.value !== url) {
      frameKey.value += 1;
      frameUrl.value = url;
    }
    await nextTick();
    const result = await waitForTarget(() => inspectTarget(frame.value, current.route, current.anchor), controller.signal);
    if (controller.signal.aborted) return;
    if (result.kind === 'ready') return play(result.element, controller.signal);
    if (result.kind === 'denied') {
      markDenied();
      const fallback = nextIndex(index.value, direction, steps, denied.value);
      if (fallback !== undefined) return void go(fallback, false, direction);
      if (direction === -1 && next.value !== undefined) return void go(next.value);
      return finish();
    }
    const loadedRoute = frame.value?.contentDocument?.documentElement.dataset.tourRoute;
    fail(result.kind === 'missing' && loadedRoute !== current.route ? { kind: 'route' } : result);
  }

  function restart(): void {
    const first = nextIndex(-1, 1, steps, denied.value);
    if (first !== undefined) void go(first, true);
  }

  function togglePause(): void { paused.value = !paused.value; }

  watch([index, mode, speed, paused, phase], () => {
    if (phase.value !== 'complete' && phase.value !== 'empty') {
      saveTourProgress({ id: step.value.id, mode: mode.value, speed: speed.value, paused: paused.value, returnTo: origin.returnTo, scrollTop: origin.scrollTop });
    }
  }, { immediate: true });

  let motion: MediaQueryList;
  const updateMotion = () => { reduceMotion.value = motion.matches; };
  onMounted(() => {
    motion = window.matchMedia('(prefers-reduced-motion: reduce)');
    updateMotion();
    motion.addEventListener('change', updateMotion);
    void go(index.value);
  });
  onUnmounted(() => {
    stop();
    motion?.removeEventListener('change', updateMotion);
  });

  return { origin, index, step, mode, speed, paused, denied, previous, next, phase, failure, highlight, cursor, arrived, frame, frameUrl, frameKey, reduceMotion, go, move, restart, togglePause };
}
