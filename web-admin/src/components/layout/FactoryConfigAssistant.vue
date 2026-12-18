<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import request from '@/api/request';
import { useT } from '@/i18n-pilot/useT';
import { setFactoryLocale } from '@/i18n/preferences';

const { t } = useT();
const props = defineProps<{ factoryId: string }>();
type Contract = 'shortage' | 'trade-calibers' | 'language';
type Value = boolean | string;
type Preview = {
  status: string;
  message: string;
  resultData?: { configurationContract: Contract; operationId: string };
  confirmableAction?: {
    confirmToken: string;
    expiresAt: string;
    currentValues: Record<string, Value>;
    newValues: Record<string, Value>;
  };
};
type Readback = { operationId: string; label: string; current: Value; undoOf: string | null };
const scope = '/' + encodeURIComponent(props.factoryId);
const endpoint = scope + '/ai-config/assistant';
const abort = new AbortController();
const enabled = ref(false);
const open = ref(false);
const busy = ref(false);
const input = ref('');
const message = ref('');
const card = ref<Preview>();
const receipt = ref<Readback & { contract: Contract }>();
const launcherPosition = ref<{ left: number; top: number }>();
const dragState = ref<{ pointerId: number; startX: number; startY: number; left: number; top: number; moved: boolean }>();

const launcherStyle = computed(() => launcherPosition.value
  ? { left: `${launcherPosition.value.left}px`, top: `${launcherPosition.value.top}px`, right: 'auto', bottom: 'auto' }
  : undefined);

function clamp(value: number, min: number, max: number): number {
  return Math.min(Math.max(value, min), Math.max(min, max));
}

function startLauncherDrag(event: PointerEvent): void {
  const target = event.currentTarget;
  if (!(target instanceof HTMLElement)) return;
  const rect = target.getBoundingClientRect();
  dragState.value = {
    pointerId: event.pointerId, startX: event.clientX, startY: event.clientY,
    left: rect.left, top: rect.top, moved: false,
  };
  target.setPointerCapture(event.pointerId);
}

function moveLauncher(event: PointerEvent): void {
  const state = dragState.value;
  if (!state || state.pointerId !== event.pointerId) return;
  const dx = event.clientX - state.startX;
  const dy = event.clientY - state.startY;
  if (Math.abs(dx) > 4 || Math.abs(dy) > 4) state.moved = true;
  if (!state.moved) return;
  const target = event.currentTarget;
  const width = target instanceof HTMLElement ? target.offsetWidth : 160;
  const height = target instanceof HTMLElement ? target.offsetHeight : 40;
  launcherPosition.value = {
    left: clamp(state.left + dx, 8, window.innerWidth - width - 8),
    top: clamp(state.top + dy, 8, window.innerHeight - height - 8),
  };
  event.preventDefault();
}

function finishLauncherDrag(event: PointerEvent): void {
  const state = dragState.value;
  if (!state || state.pointerId !== event.pointerId) return;
  const target = event.currentTarget;
  if (target instanceof HTMLElement && target.hasPointerCapture(event.pointerId)) target.releasePointerCapture(event.pointerId);
  // A pointer-up is followed by click for a button; keep a moved launcher from
  // accidentally opening the drawer while it is being repositioned.
  if (state.moved) window.setTimeout(() => { if (dragState.value === state) dragState.value = undefined; }, 0);
  else dragState.value = undefined;
}

function openLauncher(): void {
  if (dragState.value?.moved) return;
  open.value = true;
}

onMounted(async () => {
  try {
    const options = { _silent: true, signal: abort.signal };
    const response = await request.get<{ enabled: boolean }>(endpoint + '/capability', options);
    enabled.value = !abort.signal.aborted && response.data?.enabled === true;
  } catch {
    // The flag is unavailable. Keep the pilot entry closed.
  }
});
onBeforeUnmount(() => abort.abort());

async function run(action: () => Promise<void>): Promise<void> {
  if (busy.value) return;
  busy.value = true;
  message.value = '';
  try {
    await action();
  } catch (error) {
    if (!abort.signal.aborted) {
      message.value = error instanceof Error ? error.message : t('common.factoryConfigAssistant.unverified');
    }
  } finally {
    busy.value = false;
  }
}

function showPreview(response: Preview): void {
  message.value = response.message;
  card.value = response.status === 'PREVIEW' && response.confirmableAction && response.resultData
    ? response : undefined;
}

function preview(): Promise<void> {
  const utterance = input.value.trim();
  if (!utterance) return Promise.resolve();
  return run(async () => {
    card.value = undefined;
    const response = await request.post<Preview>(scope + '/ai-intents/execute', {
      intentCode: 'FACTORY_CONFIG_AGENT', sourceScope: 'factory_config_assistant',
      previewOnly: true, userInput: utterance,
    }, { signal: abort.signal });
    if (!abort.signal.aborted) showPreview(response.data);
  });
}

function confirm(): Promise<void> {
  const action = card.value?.confirmableAction;
  const target = card.value?.resultData;
  if (!action || !target) return Promise.resolve();
  return run(async () => {
    if (Date.parse(action.expiresAt) <= Date.now()) {
      card.value = undefined;
      message.value = t('common.factoryConfigAssistant.retryPreview');
      return;
    }
    const response = await request.post<Readback>(endpoint + '/' + target.configurationContract + '/confirm',
      undefined, { headers: { 'X-Cretas-Confirmation-Token': action.confirmToken }, signal: abort.signal });
    if (abort.signal.aborted) return;
    receipt.value = { ...response.data, contract: target.configurationContract };
    if (target.configurationContract === 'language') setFactoryLocale(response.data.current);
    card.value = undefined;
    message.value = response.message;
  });
}

function cancel(): Promise<void> {
  const action = card.value?.confirmableAction;
  const target = card.value?.resultData;
  if (!action || !target) return Promise.resolve();
  return run(async () => {
    if (Date.parse(action.expiresAt) <= Date.now()) {
      card.value = undefined;
      message.value = t('common.factoryConfigAssistant.expired');
      return;
    }
    const response = await request.post<{ cancelled: boolean }>(endpoint + '/' + target.configurationContract + '/cancel',
      undefined, { headers: { 'X-Cretas-Confirmation-Token': action.confirmToken }, signal: abort.signal });
    if (!abort.signal.aborted) {
      card.value = undefined;
      message.value = response.data.cancelled ? t('common.factoryConfigAssistant.cancelled') : t('common.factoryConfigAssistant.ended');
    }
  });
}

function undo(): Promise<void> {
  const committed = receipt.value;
  if (!committed || committed.undoOf) return Promise.resolve();
  return run(async () => {
    const response = await request.post<Preview>(
      endpoint + '/' + committed.contract + '/receipts/' + committed.operationId + '/undo',
      undefined, { signal: abort.signal });
    if (!abort.signal.aborted) showPreview(response.data);
  });
}

function display(value: Value | undefined): string | undefined {
  if (typeof value === 'boolean') return value ? t('common.factoryConfigAssistant.enabled') : t('common.factoryConfigAssistant.disabled');
  return value;
}
</script>

<template>
  <template v-if="enabled">
    <el-button class="config-assistant-launch" type="primary" :style="launcherStyle"
      :aria-label="t('common.factoryConfigAssistant.title')"
      :title="t('common.factoryConfigAssistant.dragHint')"
      @click="openLauncher" @pointerdown="startLauncherDrag" @pointermove="moveLauncher"
      @pointerup="finishLauncherDrag" @pointercancel="finishLauncherDrag">
      {{ t('common.factoryConfigAssistant.title') }}
    </el-button>
    <el-drawer v-model="open" :title="t('common.factoryConfigAssistant.title')" size="min(420px, 100vw)" :close-on-click-modal="false">
      <form class="config-assistant-form" @submit.prevent="preview">
        <label for="factory-config-utterance">{{ t('common.factoryConfigAssistant.prompt') }}</label>
        <el-input id="factory-config-utterance" v-model="input" type="textarea" :maxlength="1000"
          :disabled="busy" :placeholder="t('common.factoryConfigAssistant.examples')" />
        <el-button native-type="submit" :loading="busy" :disabled="!input.trim()">{{ t('common.factoryConfigAssistant.preview') }}</el-button>
      </form>
      <p v-if="message" role="status">{{ message }}</p>
      <section v-if="card?.confirmableAction" :aria-label="t('common.factoryConfigAssistant.changePreview')">
        <dl>
          <template v-for="(value, label) in card.confirmableAction.newValues" :key="label">
            <dt>{{ label }}</dt>
            <dd>{{ t('common.factoryConfigAssistant.current') }} {{ display(card.confirmableAction.currentValues[label]) }}</dd>
            <dd>{{ t('common.factoryConfigAssistant.afterConfirmation') }} {{ display(value) }}</dd>
          </template>
        </dl>
        <el-button type="primary" :loading="busy" @click="confirm">{{ t('common.factoryConfigAssistant.confirm') }}</el-button>
        <el-button :disabled="busy" @click="cancel">{{ t('common.action.cancel') }}</el-button>
      </section>
      <section v-else-if="receipt" :aria-label="t('common.factoryConfigAssistant.readback')">
        <p>{{ receipt.label }} · {{ display(receipt.current) }}</p>
        <el-button v-if="!receipt.undoOf" :loading="busy" @click="undo">{{ t('common.factoryConfigAssistant.undoPreview') }}</el-button>
      </section>
    </el-drawer>
  </template>
</template>

<style scoped>
.config-assistant-launch {
  position: fixed;
  right: 24px;
  /* Keep the launcher below the content action rail.  The previous 84px
   * offset landed directly on bottom-row buttons (for example 过账). */
  bottom: max(20px, env(safe-area-inset-bottom));
  z-index: 100;
}
/* The optional customer-service bubble owns the same lower-right corner. */
.config-assistant-launch:has(+ .inline-cs) {
  bottom: max(84px, calc(64px + env(safe-area-inset-bottom)));
}
/* The query page can scroll past any fixed launcher, including its input. */
@media (max-width: 768px) {
  .app-layout:has(.ai-query-page) > .config-assistant-launch {
    position: static;
    display: flex;
    margin: 12px auto;
  }
}
.config-assistant-form {
  display: grid;
  gap: 12px;
}
</style>
