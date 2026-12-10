import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue';
import { nextIndex, selection, type PlaybackMode, type TourStep } from './model';
import { actionText, executeTourAction, setTourInput } from './actions';
import { ANCHOR_TIMEOUT, BEFORE_PRESS_MS, DEFAULT_READING_SPEED, FRAME_BOOT_TIMEOUT, PRESS_COMMIT_MS, PRESS_FEEDBACK_MS, SETTLE_GRACE_MS, SETTLE_TIMEOUT_MS, characterDelayMs, holdMs, type ReadingSpeed } from './timing';
import { TOUR_FRAME_PARAM } from './frame';
import { loadTourProgress, saveTourProgress, takeTourOrigin } from './storage';
import { findMarker, frameAt, inspectTarget, measureFocus, pointerDuration, pointerPosition, revealInView, tourPageSettled, waitForTarget, type Highlight, type Point, type TargetResult } from './target';

function combineBounds(first: Highlight, second: Highlight): Highlight {
  const x = Math.min(first.x, second.x);
  const y = Math.min(first.y, second.y);
  return { x, y, width: Math.max(first.x + first.width, second.x + second.width) - x,
    height: Math.max(first.y + first.height, second.y + second.height) - y };
}

export function useTourPlayer(steps: readonly TourStep[], translate: (key: string) => string) {
  const saved = loadTourProgress(steps);
  const origin = saved ?? takeTourOrigin(steps[0]);
  const index = ref(saved ? steps.findIndex(step => step.id === saved.id) : 0);
  const step = computed(() => steps[index.value]);
  const mode = ref<PlaybackMode>(saved?.mode ?? 'auto');
  const speed = ref<ReadingSpeed>(saved?.speed ?? DEFAULT_READING_SPEED);
  const paused = ref(saved?.paused ?? false);
  const denied = ref<ReadonlySet<string>>(new Set());
  const noData = ref<ReadonlySet<string>>(new Set());
  const previous = computed(() => nextIndex(index.value, -1, steps, denied.value));
  const next = computed(() => nextIndex(index.value, 1, steps, denied.value));
  const phase = ref<'loading' | 'playing' | 'error' | 'complete' | 'empty'>('loading');
  const failure = ref<TargetResult>();
  const cursor = ref<Point>();
  const arrived = ref(false);
  const pressed = ref(false);
  const cue = ref(false);
  const holding = ref(false);
  const focusVisible = ref(false);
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
    focusBox.value = undefined;
    cursor.value = undefined;
    frameUrl.value = '';
    phase.value = denied.value.size === steps.length ? 'empty' : 'complete';
  }

  function fail(result: TargetResult): void {
    stop();
    focusBox.value = undefined;
    cursor.value = undefined;
    failure.value = result;
    phase.value = 'error';
  }

  function move(direction: -1 | 1, completeAtEnd = false): void {
    const destination = nextIndex(index.value, direction, steps, denied.value);
    if (destination !== undefined) void go(destination, false, direction);
    else if (completeAtEnd) finish();
  }

  function advance(): void {
    const candidate = nextIndex(index.value, 1, steps, denied.value);
    if (candidate === undefined) finish();
    else void go(candidate, false, 1, candidate === index.value + 1);
  }

  function play(target: Extract<TargetResult, { kind: 'ready' }>, signal: AbortSignal): void {
    const frameElement = frame.value;
    if (!frameElement) return;
    const current = step.value;
    const companion = current.highlightWith && findMarker(target.focus.ownerDocument, current.highlightWith);
    // A teleported input can extend beyond the dialog. Keep its field label in view.
    (companion || target.focus).scrollIntoView({ behavior: 'instant',
      block: current.action?.type === 'hover' || current.id === 'bi-analysis' ? 'center' : 'nearest', inline: companion ? 'center' : 'nearest' });
    const viewport = frameElement.getBoundingClientRect();
    const from = cursor.value ?? { x: viewport.left + viewport.width * 0.18, y: viewport.top + viewport.height * 0.28 };
    const center = ({ x, y, width, height }: Highlight): Point => ({ x: x + width / 2, y: y + height / 2 });
    const duration = reduceMotion.value ? 0 : pointerDuration(from, center(measureFocus(target.focus, frameElement)));
    let elapsed = 0;
    let actionSent = false;
    let written = 0;
    let nextCharacterAt = 0;
    let holdStart: number | undefined;
    const action = current.action;
    const text = action?.type === 'type' ? actionText(target.focus, { ...action, text: action.text ? translate(action.text) : '' }) : '';
    const letters = [...text];
    const candidateMarker = action?.type === 'type' && action.prefixLength !== undefined ? action.from : undefined;
    let candidateDeadline: number | undefined;
    let settleStart: number | undefined;
    let rect = measureFocus(target.focus, frameElement);
    const pressAt = duration + BEFORE_PRESS_MS;
    let last = performance.now();
    phase.value = 'playing';
    cursor.value = from;

    const draw = (now: number) => {
      if (signal.aborted) return;
      const state = inspectTarget(frame.value, current);
      if (state?.kind === 'api' || (state?.kind === 'route' && !actionSent)) return fail(state);
      if (state?.kind === 'denied') {
        markSkipped('denied');
        return advance();
      }
      const isPaused = mode.value === 'auto' && paused.value;
      const dt = isPaused ? 0 : Math.max(0, now - last);
      last = now;
      if (state?.kind === 'ready') {
        // Layout can move after the first scroll (lazy graph layout, scroll resets), so keep
        // the target on screen and only measure once any scrolling has finished.
        revealInView(companion || state.focus);
        rect = measureFocus(state.focus, frameElement);
      } else if (state?.kind === 'no-data') {
        markSkipped('no-data');
        return advance();
      } else if (!actionSent) {
        return fail({ kind: 'missing' });
      }
      elapsed += dt;
      focusVisible.value = state?.kind === 'ready';
      const tooltip = action?.type === 'hover' && actionSent
        ? target.focus.ownerDocument.querySelector<HTMLElement>('.tour-chart-tooltip') : null;
      const tooltipRect = tooltip?.getBoundingClientRect();
      const visibleTooltip = tooltip && tooltipRect && tooltipRect.width > 0 && tooltipRect.height > 0
        && getComputedStyle(tooltip).visibility !== 'hidden' && getComputedStyle(tooltip).opacity !== '0';
      focusBox.value = companion ? combineBounds(rect, measureFocus(companion, frameElement))
        : visibleTooltip ? combineBounds(rect, measureFocus(tooltip, frameElement)) : rect;
      arrived.value = elapsed >= duration;
      cue.value = elapsed >= pressAt;
      cursor.value = pointerPosition(from, center(rect), duration ? Math.min(1, elapsed / duration) : 1);
      pressed.value = cue.value && elapsed < pressAt + PRESS_FEEDBACK_MS
        && (action?.type === 'click' || action?.type === 'type' || action?.type === 'select');
      if (state?.kind === 'ready' && !actionSent && elapsed >= (action?.type === 'hover' ? duration : pressAt + PRESS_COMMIT_MS) && !isPaused) {
        actionSent = true;
        if (action?.type === 'type') {
          setTourInput(state.focus, '');
          nextCharacterAt = elapsed + characterDelayMs(0);
        } else {
          executeTourAction(state.focus, action);
          if (action?.type === 'hover') {
            const hoverFocus = state.focus;
            signal.addEventListener('abort', () => hoverFocus.dispatchEvent(new Event('tour-hover-end')), { once: true });
          }
        }
      }
      if (actionSent && written < letters.length && elapsed >= nextCharacterAt && !isPaused) {
        setTourInput(target.focus, letters.slice(0, ++written).join(''));
        nextCharacterAt = elapsed + characterDelayMs(written);
      }
      if (actionSent && written === letters.length) {
        if (candidateMarker && holdStart === undefined) {
          const candidate = findMarker(target.focus.ownerDocument, candidateMarker);
          if (!text || !candidate?.textContent?.trim().startsWith(text)) {
            candidateDeadline ??= elapsed + ANCHOR_TIMEOUT;
            if (elapsed >= candidateDeadline) return fail({ kind: 'missing' });
            animation = requestAnimationFrame(draw);
            return;
          }
        }
        if (holdStart === undefined && action && current.kind === 'transition') {
          // The click may reload the page's data; do not move on while it still shows the old numbers.
          settleStart ??= elapsed;
          const waited = elapsed - settleStart;
          if (waited < SETTLE_GRACE_MS || (waited < SETTLE_TIMEOUT_MS && !tourPageSettled(target.focus.ownerDocument))) {
            animation = requestAnimationFrame(draw);
            return;
          }
        }
        holdStart ??= elapsed;
        holding.value = true;
        if (!isPaused && mode.value === 'auto' && elapsed - holdStart >= holdMs(current, translate(current.bubble), speed.value)) {
          return advance();
        }
      }
      animation = requestAnimationFrame(draw);
    };
    animation = requestAnimationFrame(draw);
  }

  function markSkipped(reason: 'no-data' | 'denied', fromIndex = index.value): void {
    const current = steps[fromIndex];
    const ids = current.scene ? steps.slice(fromIndex).filter(item => item.scene === current.scene).map(item => item.id) : [current.id];
    denied.value = new Set([...denied.value, ...ids]);
    if (reason === 'no-data') noData.value = new Set([...noData.value, ...ids]);
  }

  async function settleAfter(doc: Document, signal: AbortSignal): Promise<void> {
    const sleep = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms));
    await sleep(SETTLE_GRACE_MS);
    for (let waited = SETTLE_GRACE_MS; waited < SETTLE_TIMEOUT_MS && !signal.aborted && !tourPageSettled(doc); waited += 100) {
      await sleep(100);
    }
  }

  async function go(destination: number, reload = false, direction: -1 | 1 = 1, continueScene = false): Promise<void> {
    if (selection(destination, steps, denied.value) === undefined) return;
    const current = steps[destination];
    const reuse = !reload && continueScene && current.scene && current.scene === step.value.scene && frame.value;
    stop();
    const controller = new AbortController();
    run = controller;
    index.value = destination;
    phase.value = 'loading';
    failure.value = undefined;
    focusBox.value = undefined;
    arrived.value = false;
    pressed.value = false;
    cue.value = false;
    holding.value = false;
    focusVisible.value = false;
    const start = current.scene ? steps.findIndex(item => item.scene === current.scene) : destination;
    if (!reuse) {
      const first = steps[start];
      const query = new URLSearchParams({ ...first.query, [TOUR_FRAME_PARAM]: '1' });
      frameKey.value += 1;
      frameUrl.value = `${first.route}?${query}`;
    }
    await nextTick();
    let result: TargetResult = { kind: 'missing' };
    let candidate = reuse ? destination : start;
    for (; candidate <= destination; candidate += 1) {
      const item = steps[candidate];
      result = await waitForTarget(() => {
        const state = inspectTarget(frame.value, item);
        // A marked click in the preceding step can enter a detail route asynchronously.
        return state?.kind === 'route' && item.route !== steps[candidate - 1]?.route
          && !frame.value?.contentDocument?.documentElement?.dataset.tourRouteError ? undefined : state;
      }, controller.signal, ANCHOR_TIMEOUT, { ready: () => frameAt(frame.value, item.route), timeout: FRAME_BOOT_TIMEOUT });
      if (result.kind !== 'ready' || candidate === destination) break;
      if (item.action?.type === 'type') {
        const { text } = item.action;
        setTourInput(result.focus, actionText(result.focus, { ...item.action, text: text ? translate(text) : '' }));
      }
      else if (item.action?.type !== 'hover') executeTourAction(result.focus, item.action);
      await nextTick();
      // A replayed transition (e.g. a period switch) reloads data; the next step must not read the old data state.
      if (item.kind === 'transition' && item.action) await settleAfter(result.focus.ownerDocument, controller.signal);
    }
    if (controller.signal.aborted) return;
    if (result.kind === 'ready') return play(result, controller.signal);
    if (result.kind === 'denied' || result.kind === 'no-data') {
      markSkipped(result.kind, candidate);
      const fallback = nextIndex(index.value, direction, steps, denied.value);
      if (fallback !== undefined) return void go(fallback, false, direction);
      if (direction === -1 && next.value !== undefined) return void go(next.value);
      return finish();
    }
    fail(result.kind === 'missing' && !frame.value?.contentDocument?.documentElement?.dataset.tourRoute ? { kind: 'route' } : result);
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

  return { origin, index, step, mode, speed, paused, denied, noData, previous, next, phase, failure, focusBox, focusVisible, cursor, arrived, pressed, cue, holding, frame, frameUrl, frameKey, reduceMotion, go, move, restart, togglePause };
}
