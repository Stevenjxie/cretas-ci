<script setup lang="ts">
import { computed, nextTick, ref, watchPostEffect } from 'vue';
import { useI18n } from 'vue-i18n';
import { ArrowLeft, ArrowRight, Close, RefreshRight, VideoPause, VideoPlay } from '@element-plus/icons-vue';
import { customerTour } from '@/demo/tour/customer';
import type { Progress } from '@/demo/tour/model';
import { placeBubble, type BubbleSide } from '@/demo/tour/target';
import { useTourPlayer } from '@/demo/tour/useTourPlayer';
import { CURSOR_FADE_MS, CURSOR_PRESS_MS, PRESS_FEEDBACK_MS, bubbleLength } from '@/demo/tour/timing';

const emit = defineEmits<{ exit: [origin: Pick<Progress, 'returnTo' | 'scrollTop'>] }>();
const { t } = useI18n();
const {
  origin, index, step, mode, speed, paused, denied, noData, previous, next, phase, failure, focusBox, focusVisible, cursor, arrived, pressed, cue, holding,
  frame, frameUrl, frameKey, reduceMotion, go, move, restart, togglePause,
} = useTourPlayer(customerTour, t);

const stage = ref<HTMLElement>();
const bubble = ref<HTMLElement>();
const contentsOpen = ref(false);
const contentsTrigger = ref<HTMLButtonElement>();
const contentsList = ref<HTMLElement>();
const bubblePosition = ref<{ x: number; y: number; side: BubbleSide }>();
const spotlight = focusBox;
const bubbleText = computed(() => t(step.value.bubble));
const animationTimes = {
  '--tour-press-ms': `${PRESS_FEEDBACK_MS}ms`,
  '--tour-cursor-press-ms': `${CURSOR_PRESS_MS}ms`,
  '--tour-cursor-fade-ms': `${CURSOR_FADE_MS}ms`,
};
const isDone = computed(() => phase.value === 'complete' || phase.value === 'empty');
const skipLabel = (id: string) => t(noData.value.has(id) ? 'common.demoTour.noData' : 'common.demoTour.denied');
const failureReason = computed(() => {
  const reason = failure.value;
  if (reason?.kind === 'api') return /^\d+$/.test(reason.status)
    ? t('common.demoTour.apiStatus', { status: reason.status }) : t('common.demoTour.apiError');
  return t(reason?.kind === 'missing' ? 'common.demoTour.missing' : 'common.demoTour.routeError');
});

watchPostEffect(() => {
  if (!spotlight.value || !bubble.value || !stage.value) return;
  bubblePosition.value = placeBubble(spotlight.value, bubble.value.getBoundingClientRect(), stage.value.getBoundingClientRect(), step.value.bubbleSide);
});

function showContents(): void {
  contentsOpen.value = !contentsOpen.value;
  if (contentsOpen.value) void nextTick(() => {
    const list = contentsList.value;
    (list?.querySelector<HTMLButtonElement>('[aria-current="step"]:enabled') ?? list?.querySelector<HTMLButtonElement>('button:enabled'))?.focus();
  });
}

function closeContents(): void {
  contentsOpen.value = false;
  contentsTrigger.value?.focus();
}

function selectStep(candidate: number): void {
  closeContents();
  void go(candidate);
}

function keyboard(event: KeyboardEvent): void {
  if (event.altKey || event.ctrlKey || event.metaKey || event.repeat) return;
  if (event.key === 'Escape') {
    event.preventDefault();
    if (contentsOpen.value) closeContents();
    else emit('exit', origin);
    return;
  }
  if (contentsOpen.value || (event.target instanceof Element && event.target.closest('select, input, textarea'))) return;
  if (event.key === 'ArrowLeft') move(-1);
  else if (event.key === 'ArrowRight') move(1, phase.value === 'playing');
  else if (event.key === ' ' && mode.value === 'auto' && !(event.target instanceof Element && event.target.closest('button'))) togglePause();
  else return;
  event.preventDefault();
}

</script>

<template>
  <section class="tour-player" :style="animationTimes" :data-step="step.id" :data-phase="phase"
    :data-holding="holding" @keydown="keyboard">
    <header class="tour-header">
      <div class="tour-heading" tabindex="-1" autofocus>
        <span id="module-preview-title">{{ t('common.demoTour.entry') }}</span>
        <h1 v-if="!isDone">{{ t(step.title) }}</h1>
      </div>
      <span v-if="!isDone" class="tour-progress">
        {{ t('common.demoTour.progress', { current: index + 1, total: customerTour.length }) }}
      </span>
      <el-button :icon="Close" :aria-label="t('common.demoTour.exit')" @click="emit('exit', origin)">
        {{ t('common.demoTour.exit') }}
      </el-button>
    </header>

    <div ref="stage" class="tour-stage">
      <iframe v-if="frameUrl" :key="frameKey" ref="frame" :src="frameUrl" class="tour-frame"
        sandbox="allow-scripts allow-same-origin" :title="t('common.demoTour.frameTitle')"
        aria-hidden="true" tabindex="-1" inert />
      <div v-if="spotlight && focusVisible && phase === 'playing'" data-testid="tour-highlight" class="tour-highlight"
        :class="{ 'tour-isolate': step.isolateTarget }" :style="{
          left: spotlight.x + 'px', top: spotlight.y + 'px', width: spotlight.width + 'px', height: spotlight.height + 'px',
        }" />
      <div v-else-if="phase !== 'playing' || step.isolateTarget" class="tour-veil" :class="{ 'tour-isolate': step.isolateTarget }" />
      <div v-if="spotlight && phase === 'playing'" ref="bubble" data-testid="tour-bubble" class="tour-bubble"
        aria-live="polite" :data-side="bubblePosition?.side" :style="{
          left: (bubblePosition?.x ?? 0) + 'px', top: (bubblePosition?.y ?? 0) + 'px', visibility: bubblePosition ? 'visible' : 'hidden',
        }" :data-kind="step.kind" :data-letters="bubbleLength(bubbleText)">{{ bubbleText }}</div>
      <div v-if="pressed && focusBox && focusVisible && phase === 'playing'" class="tour-focus-press" :class="{ 'tour-still': reduceMotion }"
        data-testid="tour-focus-press" aria-hidden="true" :style="{
          left: focusBox.x + 'px', top: focusBox.y + 'px', width: focusBox.width + 'px', height: focusBox.height + 'px',
        }" />
      <div v-if="cursor && focusVisible && phase === 'playing'" class="tour-cursor" :class="{ 'tour-fade': reduceMotion, 'tour-pressed': pressed }"
        :data-arrived="arrived" :data-pressed="pressed" :data-cue="cue" data-testid="tour-cursor" aria-hidden="true"
        :style="{ transform: `translate3d(${cursor.x}px,${cursor.y}px,0)` }">
        <span v-if="pressed && !reduceMotion" class="tour-ripple" />
        <svg viewBox="0 0 26 30" width="26" height="30" fill="none" aria-hidden="true">
          <path d="M2 2L2 23L8 18L13 27L17 25L12 16L23 15L2 2Z" fill="#14263d" stroke="white" stroke-width="2" stroke-linejoin="round"/>
        </svg>
      </div>

      <div v-if="phase === 'loading'" class="tour-status" role="status">{{ t('common.demoTour.loading') }}</div>
      <div v-else-if="phase === 'error'" class="tour-status tour-status-card" data-testid="tour-error">
        <p role="alert">{{ t('common.demoTour.failure', { reason: failureReason }) }}</p>
        <div class="tour-actions">
          <el-button type="primary" :aria-label="t('common.demoTour.retry')" @click="go(index, true)">{{ t('common.demoTour.retry') }}</el-button>
          <el-button :aria-label="t('common.demoTour.skip')" @click="move(1, true)">{{ t('common.demoTour.skip') }}</el-button>
          <el-button :aria-label="t('common.demoTour.exit')" @click="emit('exit', origin)">{{ t('common.demoTour.exit') }}</el-button>
        </div>
      </div>
      <div v-else-if="isDone" class="tour-status tour-status-card" role="status">
        <p>{{ t(phase === 'empty' ? 'common.demoTour.empty' : 'common.demoTour.complete') }}</p>
        <div v-if="phase === 'complete'" class="tour-actions">
          <el-button type="primary" :aria-label="t('common.demoTour.restart')" @click="restart">{{ t('common.demoTour.restart') }}</el-button>
        </div>
      </div>
    </div>

    <footer class="tour-controls">
      <div class="tour-actions">
        <el-button :icon="ArrowLeft" :disabled="previous === undefined" :aria-label="t('common.demoTour.previous')" @click="move(-1)">
          {{ t('common.demoTour.previous') }}
        </el-button>
        <el-button :icon="paused ? VideoPlay : VideoPause" :disabled="isDone || phase === 'error' || mode === 'manual'"
          :aria-label="t(paused ? 'common.demoTour.resume' : 'common.demoTour.pause')" @click="togglePause">
          {{ t(paused ? 'common.demoTour.resume' : 'common.demoTour.pause') }}
        </el-button>
        <el-button type="primary" :icon="ArrowRight" :disabled="isDone || phase === 'error'"
          :aria-label="t('common.demoTour.next')" @click="move(1, true)">{{ t('common.demoTour.next') }}</el-button>
        <el-button :icon="RefreshRight" :disabled="isDone" :aria-label="t('common.demoTour.replay')" @click="go(index, phase === 'error')">
          {{ t('common.demoTour.replay') }}
        </el-button>
      </div>
      <div class="tour-options">
        <label>{{ t('common.demoTour.speed') }}
          <select v-model="speed" :aria-label="t('common.demoTour.speed')">
            <option value="slow">{{ t('common.demoTour.speedSlow') }}</option>
            <option value="medium">{{ t('common.demoTour.speedMedium') }}</option>
            <option value="fast">{{ t('common.demoTour.speedFast') }}</option>
          </select>
        </label>
        <label>{{ t('common.demoTour.mode') }}
          <select v-model="mode" :aria-label="t('common.demoTour.mode')" @change="paused = false">
            <option value="auto">{{ t('common.demoTour.auto') }}</option>
            <option value="manual">{{ t('common.demoTour.manual') }}</option>
          </select>
        </label>
        <button ref="contentsTrigger" type="button" class="tour-directory-button" :aria-expanded="contentsOpen"
          aria-controls="tour-directory" :aria-label="t('common.demoTour.contents')" @click="showContents">
          {{ t('common.demoTour.contents') }}
        </button>
      </div>
      <nav v-if="contentsOpen" id="tour-directory" ref="contentsList" class="tour-directory" :aria-label="t('common.demoTour.contents')">
        <ol>
          <li v-for="(item, candidate) in customerTour" :key="item.id">
            <button type="button" :disabled="denied.has(item.id)" :aria-current="candidate === index ? 'step' : undefined"
              :aria-label="denied.has(item.id) ? `${t(item.title)} · ${skipLabel(item.id)}` : t(item.title)" @click="selectStep(candidate)">
              <span>{{ candidate + 1 }}</span> {{ t(item.title) }}
              <small v-if="denied.has(item.id)">{{ skipLabel(item.id) }}</small>
            </button>
          </li>
        </ol>
      </nav>
    </footer>
  </section>
</template>

<style scoped src="./tour-player.css"></style>
