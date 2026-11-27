import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue';
import { BEFORE_PRESS_MS, DEFAULT_HOLD_SECONDS, PRESS_FEEDBACK_MS, nextIndex, selection, type PlaybackMode, type PlaybackSpeed, type TourStep } from './model';
import { TOUR_FRAME_PARAM } from './frame';
import { loadTourProgress, saveTourProgress, takeTourOrigin } from './storage';
import { activateReadOnlyFocus, inspectTarget, measureFocus, measureHighlight, pointerDuration, pointerPosition, waitForTarget, type Highlight, type Point, type TargetResult } from './target';

export function useTourPlayer(steps: readonly TourStep[]) {
  const saved = loadTourProgress(steps);
  const origin = saved ?? takeTourOrigin(steps[0]);
  const index = ref(saved ? steps.findIndex(step => step.id === saved.id) : 0);
  const step = computed(() => steps[index.value]);
  const mode = ref<PlaybackMode>(saved?.mode ?? 'auto');
  const speed = ref<PlaybackSpeed>(saved?.speed ?? 1);
  const paused = ref(saved?.paused ?? false);
  const denied = ref<ReadonlySet<string>>(new Set());
  const noData = ref<ReadonlySet<string>>(new Set());
  const previous = computed(() => nextIndex(index.value, -1, steps, denied.value));
  const next = computed(() => nextIndex(index.value, 1, steps, denied.value));
  const phase = ref<'loading' | 'playing' | 'error' | 'complete' | 'empty'>('loading');
  const failure = ref<TargetResult>();
  const highlight = ref<Highlight>();
  const cursor = ref<Point>();
  const arrived = ref(false);
  const pressed = ref(false);
  const focusBox = ref<Highlight>();
  const frame = ref<HTMLIFrameElement>();
  const frameUrl = ref('');
  const frameKey = ref(0);
  const reduceMotion = ref(false);
  let run = new AbortController();
  let animation = 0;

  function stop(): void {
    run.abort();
    cancelAnimationFrame(animation);
  }

  function finish(): void {
    stop();
    highlight.value = undefined;
    cursor.value = undefined;
    frameUrl.value = '';
    phase.value = denied.value.size === steps.length ? 'empty' : 'complete';
  }

  function fail(result: TargetResult): void {
    stop();
    highlight.value = undefined;
    cursor.value = undefined;
    failure.value = result;
    phase.value = 'error';
  }

  function move(direction: -1 | 1, completeAtEnd = false): void {
    const destination = nextIndex(index.value, direction, steps, denied.value);
    if (destination !== undefined) void go(destination, false, direction);
    else if (completeAtEnd) finish();
  }

  function play(target: Extract<TargetResult, { kind: 'ready' }>, signal: AbortSignal): void {
    const frameElement = frame.value;
    if (!frameElement) return;
    const current = step.value;
    target.focus.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'nearest' });
    const viewport = frameElement.getBoundingClientRect();
    const from = cursor.value ?? { x: viewport.left + viewport.width * 0.18, y: viewport.top + viewport.height * 0.28 };
    const center = ({ x, y, width, height }: Highlight): Point => ({ x: x + width / 2, y: y + height / 2 });
    const duration = reduceMotion.value ? 0 : pointerDuration(from, center(measureFocus(target.focus, frameElement)));
    let elapsed = 0;
    let actionSent = false;
    let last = performance.now();
    phase.value = 'playing';
    cursor.value = from;

    const draw = (now: number) => {
      if (signal.aborted) return;
      const state = inspectTarget(frame.value, current);
      if (state?.kind === 'api' || state?.kind === 'route') return fail(state);
      if (state?.kind === 'denied') {
        markSkipped('denied');
        return move(1, true);
      }
      const isPaused = mode.value === 'auto' && paused.value;
      const dt = isPaused ? 0 : Math.max(0, now - last) * speed.value;
      last = now;
      if (state?.kind === 'ready') {
        const rect = measureFocus(state.focus, frameElement);
        focusBox.value = rect;
        highlight.value = measureHighlight(state.element, frameElement, state.focus);
        const holdTime = elapsed - duration - BEFORE_PRESS_MS;
        arrived.value = elapsed >= duration;
        cursor.value = pointerPosition(from, center(rect), duration ? Math.min(1, elapsed / duration) : 1);
        pressed.value = holdTime >= 0 && holdTime < PRESS_FEEDBACK_MS && current.action !== 'hover';
        if (current.action === 'click' && !actionSent && holdTime >= 220 && !isPaused) {
          actionSent = true;
          activateReadOnlyFocus(state.focus);
        }
        if (!isPaused && mode.value === 'auto' && holdTime >= (current.holdSeconds ?? DEFAULT_HOLD_SECONDS) * 1000) {
          return move(1, true);
        }
        elapsed += dt;
      } else if (state?.kind === 'no-data') {
        markSkipped('no-data');
        return move(1, true);
      } else {
        return fail({ kind: 'missing' });
      }
      animation = requestAnimationFrame(draw);
    };
    animation = requestAnimationFrame(draw);
  }

  function markSkipped(reason: 'no-data' | 'denied'): void {
    denied.value = new Set([...denied.value, step.value.id]);
    if (reason === 'no-data') noData.value = new Set([...noData.value, step.value.id]);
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
    focusBox.value = undefined;
    arrived.value = false;
    pressed.value = false;
    const current = step.value;
    const query = new URLSearchParams({ ...current.query, [TOUR_FRAME_PARAM]: '1' });
    const url = `${current.route}?${query}`;
    if (reload || current.action === 'click' || frameUrl.value !== url) {
      frameKey.value += 1;
      frameUrl.value = url;
    }
    await nextTick();
    const result = await waitForTarget(() => inspectTarget(frame.value, current), controller.signal);
    if (controller.signal.aborted) return;
    if (result.kind === 'ready') return play(result, controller.signal);
    if (result.kind === 'denied' || result.kind === 'no-data') {
      markSkipped(result.kind);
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

  return { origin, index, step, mode, speed, paused, denied, noData, previous, next, phase, failure, highlight, focusBox, cursor, arrived, pressed, frame, frameUrl, frameKey, reduceMotion, go, move, restart, togglePause };
}
