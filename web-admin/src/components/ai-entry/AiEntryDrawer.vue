<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { ref, nextTick, watch, computed, onBeforeUnmount } from 'vue';
import { marked } from 'marked';
import DOMPurify from 'dompurify';
import { useAiChat } from '@/composables/useAiChat';
import { ITEM_KEY_LABELS, type AiEntryConfig, type FieldDef } from './types';

const { t } = useT();
const localize = t;

const props = defineProps<{
  modelValue: boolean;
  config: AiEntryConfig;
  confirmGuard?: (params: Record<string, unknown>) => string | null;
  guardActionLabel?: string;
  initialInput?: string;
}>();

const emit = defineEmits<{
  'update:modelValue': [value: boolean];
  'fill-form': [params: Record<string, unknown>];
  'guard-action': [];
}>();

const { messages, loading, previewParams, sendMessage, retry, continueEditing, confirmParams, reset } = useAiChat(props.config);
const HIDDEN_PREVIEW_KEYS = new Set(['factoryId', 'userId', 'createdBy', 'updatedBy', 'createdAt', 'updatedAt', 'token', 'accessToken', 'refreshToken', 'password']);
const previewFields = computed(() => {
  const fields = props.config.fields.filter((field) => !HIDDEN_PREVIEW_KEYS.has(field.key));
  const known = new Set(fields.map((field) => field.key));
  const extra = Object.keys(previewParams.value || {})
    .filter((key) => !known.has(key) && !HIDDEN_PREVIEW_KEYS.has(key)
      && previewParams.value?.[key] !== undefined && previewParams.value?.[key] !== null && previewParams.value?.[key] !== '')
    .map((key) => ({ key, label: itemKeyLabel(key), required: false }));
  return [...fields, ...extra];
});

/** W1: 骨架屏 3 条, 宽度 92% / 78% / 62%; 超过 3 秒没回就把文字从「正在理解」换成「正在处理」 */
const SKELETON_BAR_WIDTHS = [92, 78, 62] as const;
const slowLoading = ref(false);
let slowTimer: ReturnType<typeof setTimeout> | null = null;
function clearSlowTimer() {
  if (slowTimer) clearTimeout(slowTimer);
  slowTimer = null;
}
watch(loading, (isLoading) => {
  clearSlowTimer();
  slowLoading.value = false;
  if (isLoading) slowTimer = setTimeout(() => { slowLoading.value = true; }, 3000);
});
onBeforeUnmount(clearSlowTimer);

const chatInput = ref('');
const chatContainer = ref<HTMLElement | null>(null);
const showTutorial = ref(false);

// Animated tutorial: step-by-step walkthrough
const tutorialStep = ref(0);
const tutorialActive = ref(false); // true = playing animated walkthrough

const currentTutorialData = computed(() => props.config.tutorialSteps[tutorialStep.value]);
const tutorialProgress = computed(() => ((tutorialStep.value + 1) / props.config.tutorialSteps.length) * 100);

// Count filled fields in preview
const filledFieldCount = computed(() => {
  if (!previewParams.value) return 0;
  return config.fields.filter(f => {
    const val = previewParams.value?.[f.key];
    return val !== null && val !== undefined && val !== '' && val !== '-';
  }).length;
});
const guardMessage = computed(() => (
  previewParams.value && props.confirmGuard ? props.confirmGuard(previewParams.value) : null
));

const { config } = props;

function startTutorial() {
  showTutorial.value = true;
  tutorialActive.value = true;
  tutorialStep.value = 0;
}

function nextStep() {
  if (tutorialStep.value < props.config.tutorialSteps.length - 1) {
    tutorialStep.value++;
  } else {
    tutorialActive.value = false;
  }
}

function prevStep() {
  if (tutorialStep.value > 0) {
    tutorialStep.value--;
  }
}

function skipTutorial() {
  tutorialActive.value = false;
}

function backToChat() {
  showTutorial.value = false;
  tutorialActive.value = false;
}

function renderMarkdown(content: string): string {
  try {
    // 2026-07-28: 不再需要剥 ```json {"action":"FILL_FORM"} ``` —— /form-assistant/parse
    // 把字段值放在 fieldValues 里，气泡文本本来就只有给人看的话。
    return DOMPurify.sanitize(marked.parse(content) as string);
  } catch {
    return content;
  }
}

/**
 * AI 对话标准 N1: 只有用户本来就在底部附近 (120px 内) 才自动滚到底; 往上翻着看别的时, 新内容不把人拽回去。
 * 「本来」要在新内容渲染之前量, 所以用 flush:'pre' 的 watch 记一笔 (渲染之后量 scrollHeight 已经变大了)。
 * 用户自己发消息 / 点重试 (force) 一定滚。
 */
let followBottom = true;
function isNearBottom(): boolean {
  const el = chatContainer.value;
  if (!el) return true;
  return el.scrollHeight - el.scrollTop - el.clientHeight <= 120;
}
watch([() => messages.value.length, previewParams], () => { followBottom = isNearBottom(); }, { flush: 'pre' });

function scrollToBottom(force = false) {
  nextTick(() => {
    if (!chatContainer.value) return;
    if (!force && !followBottom) return;
    chatContainer.value.scrollTo({
      top: chatContainer.value.scrollHeight,
      behavior: 'smooth',
    });
  });
}

async function handleSend() {
  const text = chatInput.value.trim();
  if (!text || loading.value) return;
  chatInput.value = '';
  scrollToBottom(true);
  await sendMessage(text);
  await nextTick();
  scrollToBottom();
}

async function handleRetry() {
  scrollToBottom(true);
  await retry();
  await nextTick();
  scrollToBottom();
}

function handleInputKeydown(e: KeyboardEvent) {
  // Enter alone sends; Shift+Enter adds newline
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault();
    handleSend();
  }
}

async function handleExampleClick(example: string) {
  showTutorial.value = false;
  tutorialActive.value = false;
  chatInput.value = '';
  scrollToBottom(true);
  await sendMessage(example);
  await nextTick();
  scrollToBottom();
}

function handleFillForm() {
  if (guardMessage.value) return;
  const params = confirmParams();
  emit('update:modelValue', false);
  emit('fill-form', params);
}

function handleContinueEdit() {
  continueEditing();
}

function isFieldFilled(key: string): boolean {
  if (!previewParams.value) return false;
  const val = previewParams.value[key];
  if (val === null || val === undefined || val === '') return false;
  if (Array.isArray(val) && val.length === 0) return false;
  return true;
}

/** V1: 没填 / 算不出的值用文字写状态, 不写 `—` / `-` / 空 */
const emptyValueText = () => t('common.ai_entry.empty_b336a174cd1f');

/**
 * 明细项的键名: 有中文名的显示中文; 没有的英文键**照原样显示键名, 不藏**
 * (写入前用户要看得见 AI 收集到的全部内容 —— 标准 H3 优先于 V3; ⛔ 不回落成驼峰拆分)。
 */
function fieldDisplayLabel(field: FieldDef): string {
  return field.displayLabel ?? field.label;
}

function itemKeyLabel(key: string): string {
  return Object.prototype.hasOwnProperty.call(ITEM_KEY_LABELS, key) ? ITEM_KEY_LABELS[key] : key;
}

function formatPreviewValue(key: string, value: unknown): string {
  if (value === null || value === undefined || value === '') return emptyValueText();
  if (Array.isArray(value)) {
    if (value.length === 0) return emptyValueText();
    return value.map((item, i) => {
      if (typeof item === 'object' && item !== null) {
        const parts = Object.entries(item)
          .filter(([k, v]) => !HIDDEN_PREVIEW_KEYS.has(k) && v !== undefined && v !== '' && v !== null)
          .map(([k, v]) => `${itemKeyLabel(k)}：${v}`);
        return `(${i + 1}) ${parts.join('，')}`;
      }
      return String(item);
    }).join('\n');
  }
  if (key === 'productCategory') {
    const map: Record<string, string> = {
      FINISHED_PRODUCT: t('common.ai_entry.preview_finished_product_55bf161cae0a'), RAW_MATERIAL: t('common.ai_entry.preview_raw_material_e63280c7ebcc'), PACKAGING: t('common.ai_entry.preview_packaging_32bd9e27c22a'),
      SEMI_FINISHED: t('common.ai_entry.preview_semi_finished_763f1c2543bd'),
      SEASONING: t('common.ai_entry.preview_seasoning_4b576d6c8a58'), CUSTOMER_MATERIAL: t('common.ai_entry.preview_customer_material_71fed5ec2839'),
      CONTRACT_MANUFACTURING: t('common.ai_entry.preview_contract_manufacturing_b6f02a4656ed'),
    };
    return map[String(value)] || String(value);
  }
  if (key === 'purchaseType') {
    const map: Record<string, string> = { get DIRECT() { return localize('common.aientrydrawer.direct_ba6852c021fe'); }, get HQ_UNIFIED() { return localize('common.aientrydrawer.hq_unified_8b53dd35dea5'); }, get URGENT() { return localize('common.aientrydrawer.urgent_3560617612dd'); } };
    return map[String(value)] || String(value);
  }
  return String(value);
}

watch(() => props.modelValue, (visible) => {
  if (visible) {
    reset();
    chatInput.value = props.initialInput || '';
    showTutorial.value = false;
    tutorialActive.value = false;
    tutorialStep.value = 0;
  }
}, { immediate: true });
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    @update:model-value="emit('update:modelValue', $event)"
    :title="config.title"
    size="45%"
    direction="rtl"
    class="ai-entry-drawer"
  >
    <template #header="{ titleId, titleClass }">
      <div class="drawer-header">
        <div class="drawer-header-left">
          <span :id="titleId" :class="titleClass">{{ config.title }}</span>
          <span class="scope-badge">{{ config.scopeLabel }}</span>
        </div>
        <el-button
          v-if="!showTutorial"
          text
          class="tutorial-btn"
          @click="startTutorial"
        >
          <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="margin-right: 4px; vertical-align: -2px">
            <circle cx="12" cy="12" r="10"/><path d="M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3"/><line x1="12" y1="17" x2="12.01" y2="17"/>
          </svg>
          {{ t('common.aientrydrawer.text_fec45092945f') }}
        </el-button>
        <el-button
          v-else
          text
          class="tutorial-btn"
          @click="backToChat"
        >
          <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="margin-right: 4px; vertical-align: -2px">
            <line x1="19" y1="12" x2="5" y2="12"/><polyline points="12 19 5 12 12 5"/>
          </svg>
          {{ t('common.aientrydrawer.text_39755d00a27c') }}
        </el-button>
      </div>
    </template>

    <div class="ai-chat-container">

      <!-- ============ Animated Tutorial Walkthrough ============ -->
      <Transition name="fade-slide" mode="out-in">
        <div v-if="showTutorial && tutorialActive" class="tutorial-walkthrough" :key="'walkthrough'">
          <!-- Progress bar + dots -->
          <div class="progress-section">
            <div class="progress-track">
              <div class="progress-fill" :style="{ width: tutorialProgress + '%' }" />
            </div>
            <div class="progress-dots">
              <span
                v-for="(_, idx) in config.tutorialSteps"
                :key="idx"
                class="progress-dot"
                :class="{ active: idx === tutorialStep, done: idx < tutorialStep }"
                @click="tutorialStep = idx"
              />
            </div>
          </div>

          <!-- Animated step card -->
          <Transition name="step-slide" mode="out-in">
            <div class="step-card" :key="tutorialStep">
              <div class="step-card-number">{{ currentTutorialData.icon }}</div>
              <div class="step-card-title">{{ currentTutorialData.title }}</div>
              <div class="step-card-desc">{{ currentTutorialData.description }}</div>

              <!-- Visual demo area -->
              <div class="step-demo">
                <div v-if="tutorialStep === 0" class="demo-input-mock">
                  <div class="demo-label">{{ t('common.aientrydrawer.text_8a5dcce3a970') }}</div>
                  <div class="demo-typing">
                    <span class="typing-text">{{ config.examples[0] }}</span>
                    <span class="typing-cursor">|</span>
                  </div>
                </div>
                <div v-else-if="tutorialStep === 1" class="demo-chat-mock">
                  <div class="demo-bubble demo-user">{{ config.examples[0].slice(0, 20) }}...</div>
                  <div class="demo-bubble demo-ai">{{ t('common.aientrydrawer.text_08c6972738ad') }}</div>
                  <div class="demo-bubble demo-user">{{ t('common.aientrydrawer.text_b1d841b978fb') }}</div>
                </div>
                <div v-else-if="tutorialStep === 2" class="demo-preview-mock">
                  <div class="demo-preview-row" v-for="f in config.fields.slice(0, 3)" :key="f.key">
                    <span class="demo-pv-label">{{ fieldDisplayLabel(f) }}</span>
                    <span class="demo-pv-value">...</span>
                  </div>
                </div>
                <div v-else class="demo-form-mock">
                  <div class="demo-form-row" v-for="f in config.fields.slice(0, 3)" :key="f.key">
                    <span class="demo-f-label">{{ fieldDisplayLabel(f) }}</span>
                    <div class="demo-f-input" />
                  </div>
                  <div class="demo-form-btn">{{ t('common.aientrydrawer.text_fac2a67ad878') }}</div>
                </div>
              </div>
            </div>
          </Transition>

          <!-- Navigation buttons -->
          <div class="walkthrough-nav">
            <el-button v-if="tutorialStep > 0" @click="prevStep" round>{{ t('common.aientrydrawer.text_da336fdc0dbd') }}</el-button>
            <span v-else />
            <el-button text @click="skipTutorial" class="skip-btn">{{ t('common.aientrydrawer.text_fc50a99caae0') }}</el-button>
            <el-button type="primary" @click="nextStep" round>
              {{ tutorialStep < config.tutorialSteps.length - 1 ? t('common.aientrydrawer.text_acfc4e74a650') : t('common.aientrydrawer.text_715ee9dc842f') }}
            </el-button>
          </div>
        </div>

        <!-- ============ Tutorial Reference (after walkthrough done) ============ -->
        <div v-else-if="showTutorial && !tutorialActive" class="tutorial-panel" :key="'reference'">
          <div class="tutorial-title">{{ t('common.aientrydrawer.text_ea5689332762') }}</div>

          <div class="tutorial-steps">
            <div
              v-for="(step, idx) in config.tutorialSteps"
              :key="idx"
              class="tutorial-step anim-step"
              :style="{ animationDelay: idx * 0.1 + 's' }"
            >
              <div class="step-number">{{ step.icon }}</div>
              <div class="step-content">
                <div class="step-title">{{ step.title }}</div>
                <div class="step-desc">{{ step.description }}</div>
              </div>
            </div>
          </div>

          <div class="tutorial-section anim-section" style="animation-delay: 0.4s">
            <div class="tutorial-subtitle">{{ t('common.aientrydrawer.text_849835915750') }}</div>
            <div class="tutorial-examples">
              <div
                v-for="(ex, idx) in config.examples"
                :key="idx"
                class="example-card"
                @click="handleExampleClick(ex)"
              >
                <span class="example-icon">&#x27A4;</span>
                <span class="example-text">{{ ex }}</span>
              </div>
            </div>
          </div>

          <div class="tutorial-section anim-section" style="animation-delay: 0.5s">
            <div class="tutorial-subtitle">{{ t('common.aientrydrawer.text_d4fdba26a419') }}</div>
            <div class="field-list">
              <span
                v-for="field in config.fields"
                :key="field.key"
                class="field-tag"
                :class="{ required: field.required }"
              >
                {{ fieldDisplayLabel(field) }}
                <span v-if="field.required" class="req-dot">*</span>
              </span>
            </div>
            <div class="field-hint">{{ t('common.aientrydrawer.text_93045448e8c7') }}</div>
          </div>

          <div class="tutorial-tip anim-section" style="animation-delay: 0.6s">
            <div class="tip-title">{{ t('common.aientrydrawer.text_f56c6c82203b') }}</div>
            <ul class="tip-list">
              <li>{{ t('common.aientrydrawer.text_1623cd81ace5') }}</li>
              <li>{{ t('common.aientrydrawer.text_47b0d26fe404') }}</li>
              <li>{{ t('common.aientrydrawer.text_df259872efc2') }}</li>
              <li>{{ t('common.aientrydrawer.text_ea2ff9886567') }}</li>
            </ul>
          </div>

          <div class="tutorial-bottom anim-section" style="animation-delay: 0.7s">
            <el-button type="primary" size="large" round @click="backToChat" style="width: 100%">
              {{ t('common.aientrydrawer.text_715ee9dc842f') }}
            </el-button>
          </div>
        </div>

        <!-- ============ Chat Mode ============ -->
        <template v-else :key="'chat'">
          <div class="chat-area-wrapper">
            <div class="chat-messages" ref="chatContainer">
              <!-- Welcome -->
              <div v-if="messages.length === 0" class="welcome-area">
                <!-- L3: 欢迎语也是助手消息 —— 全宽、无头像、无气泡 -->
                <div class="welcome-text">{{ config.welcomeMessage }}</div>
                <div class="welcome-hint">{{ t('common.aientrydrawer.text_41267ac66e73') }}</div>
                <div class="quick-examples">
                  <div
                    v-for="(ex, idx) in config.examples"
                    :key="idx"
                    class="quick-example-chip anim-chip"
                    :style="{ animationDelay: idx * 0.1 + 0.2 + 's' }"
                    @click="handleExampleClick(ex)"
                  >
                    <span class="chip-arrow">&#x27A4;</span>
                    <span class="chip-text">{{ ex }}</span>
                  </div>
                </div>
              </div>

              <!-- Messages with animation -->
              <TransitionGroup name="msg-slide">
                <div v-for="(msg, index) in messages" :key="'msg-'+index" :class="['chat-message', msg.role]">
                  <!-- L2: 只有用户消息是浅色气泡 -->
                  <div
                    v-if="msg.role === 'user'"
                    class="user-bubble"
                    data-testid="aie-user-bubble"
                    v-html="renderMarkdown(msg.content)"
                  />
                  <!-- L1: 助手回答全宽, 无头像、无气泡; L4: 不打时间 -->
                  <div v-else class="assistant-column">
                    <div
                      class="assistant-body"
                      data-testid="aie-assistant-body"
                      v-html="renderMarkdown(msg.content)"
                    />
                    <!-- W2 / H5: 解析失败或超时都明说「没有保存任何数据」, 并给重试 -->
                    <div v-if="msg.failed" class="failed-note" data-testid="aie-failed-note">
                      <span class="failed-note-text">{{ t('common.aientrydrawer.text_65d11782fce7') }}</span>
                      <el-button
                        class="retry-btn"
                        data-testid="aie-retry"
                        :disabled="loading"
                        @click="handleRetry"
                      >{{ t('common.aientrydrawer.text_b8784c8dd563') }}</el-button>
                    </div>
                  </div>
                </div>
              </TransitionGroup>

              <!-- W1: 加载用骨架屏 (3 条 + 一行文字), 不用转圈 -->
              <Transition name="fade-up">
                <div v-if="loading" class="chat-message assistant">
                  <div class="assistant-column">
                    <div
                      class="loading-skeleton"
                      data-testid="aie-loading-skeleton"
                      role="status"
                      aria-live="polite"
                    >
                      <span
                        v-for="w in SKELETON_BAR_WIDTHS"
                        :key="w"
                        class="skeleton-bar"
                        data-testid="aie-skeleton-bar"
                        :style="{ width: `${w}%` }"
                      />
                      <span class="skeleton-caption">{{ slowLoading ? t('common.aientrydrawer.text_574ec7517de1') : t('common.aientrydrawer.text_29283b967ab6') }}</span>
                    </div>
                  </div>
                </div>
              </Transition>

              <!-- Preview Card -->
              <Transition name="card-pop">
                <div v-if="previewParams" class="preview-card">
                  <div class="preview-header">
                    <span class="preview-title">
                      <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="#2D8B57" stroke-width="2" style="vertical-align: -3px; margin-right: 6px">
                        <path d="M9 11l3 3L22 4"/><path d="M21 12v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11"/>
                      </svg>
                      {{ t('common.aientrydrawer.text_3851a3573bd7') }}
                    </span>
                    <span class="preview-count">{{ t('common.ai_entry.filled_count_64d56a24a858', { filled: filledFieldCount, total: config.fields.length }) }}</span>
                  </div>
                  <div class="preview-body" data-testid="ai-confirm-rows">
                    <div
                      v-for="field in previewFields"
                      :key="field.key"
                      class="preview-row"
                      data-testid="aie-preview-row"
                      :class="{ 'is-empty': !isFieldFilled(field.key) }"
                    >
                      <span class="preview-label">
                        <span v-if="field.required" class="required-star">*</span>
                        {{ fieldDisplayLabel(field) }}
                      </span>
                      <span class="preview-value" :class="{ 'is-array': Array.isArray(previewParams[field.key]) }">
                        {{ formatPreviewValue(field.key, previewParams[field.key]) }}
                      </span>
                      <!-- V1: 没填的行由「暂无」文字表达, 状态格不再画 `—` -->
                      <span class="preview-status">
                        <svg v-if="isFieldFilled(field.key)" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="#67c23a" stroke-width="2.5">
                          <polyline points="20 6 9 17 4 12"/>
                        </svg>
                      </span>
                    </div>
                  </div>
                  <div class="preview-actions">
                    <el-alert v-if="guardMessage" :title="guardMessage" type="warning" :closable="false" show-icon class="preview-guard" />
                    <el-button v-if="guardMessage && guardActionLabel" type="warning" plain @click="$emit('guard-action')">
                      {{ guardActionLabel }}
                    </el-button>
                    <el-button @click="handleContinueEdit" round>{{ t('common.aientrydrawer.text_da61e553aea4') }}</el-button>
                    <el-button type="primary" :disabled="Boolean(guardMessage)" @click="handleFillForm" round>
                      <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="margin-right: 4px; vertical-align: -2px">
                        <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/><line x1="16" y1="13" x2="8" y2="13"/><line x1="16" y1="17" x2="8" y2="17"/>
                      </svg>
                      {{ t('common.aientrydrawer.text_80d72ea94a50') }}
                    </el-button>
                  </div>
                </div>
              </Transition>
            </div>

            <!-- Input area — modern inline style -->
            <div class="chat-input-area">
              <div class="input-wrapper">
                <el-input
                  v-model="chatInput"
                  type="textarea"
                  :rows="1"
                  :autosize="{ minRows: 1, maxRows: 4 }"
                  :placeholder="config.placeholder"
                  @keydown="handleInputKeydown"
                  resize="none"
                />
                <button
                  class="send-btn"
                  @click="handleSend"
                  :disabled="!chatInput.trim() || loading"
                  :class="{ active: chatInput.trim() && !loading }"
                >
                  <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                    <line x1="22" y1="2" x2="11" y2="13"/><polygon points="22 2 15 22 11 13 2 9 22 2"/>
                  </svg>
                </button>
              </div>
              <div class="input-hint">{{ t('common.aientrydrawer.text_9223c3eef15c') }}</div>
            </div>
          </div>
        </template>
      </Transition>
    </div>
  </el-drawer>
</template>

<style lang="scss" scoped>
// ==================== Animations ====================
@keyframes fadeSlideIn {
  from { opacity: 0; transform: translateY(12px); }
  to { opacity: 1; transform: translateY(0); }
}

@keyframes chipSlideIn {
  from { opacity: 0; transform: translateX(-10px); }
  to { opacity: 1; transform: translateX(0); }
}

@keyframes pulse {
  0%, 80%, 100% { opacity: 0.3; transform: scale(0.8); }
  40% { opacity: 1; transform: scale(1); }
}

@keyframes shimmer {
  0% { background-position: -200% 0; }
  100% { background-position: 200% 0; }
}

// Transition: fade-slide (tutorial <-> chat)
.fade-slide-enter-active { transition: all 0.3s ease-out; }
.fade-slide-leave-active { transition: all 0.2s ease-in; }
.fade-slide-enter-from { opacity: 0; transform: translateX(20px); }
.fade-slide-leave-to { opacity: 0; transform: translateX(-20px); }

// Transition: step slide (tutorial step change)
.step-slide-enter-active { transition: all 0.35s cubic-bezier(0.34, 1.56, 0.64, 1); }
.step-slide-leave-active { transition: all 0.2s ease-in; }
.step-slide-enter-from { opacity: 0; transform: translateX(40px) scale(0.95); }
.step-slide-leave-to { opacity: 0; transform: translateX(-40px) scale(0.95); }

// Transition: message slide in
.msg-slide-enter-active { transition: all 0.3s ease-out; }
.msg-slide-enter-from { opacity: 0; transform: translateY(10px); }

// Transition: fade up
.fade-up-enter-active { transition: all 0.3s ease-out; }
.fade-up-leave-active { transition: all 0.2s ease-in; }
.fade-up-enter-from { opacity: 0; transform: translateY(8px); }
.fade-up-leave-to { opacity: 0; }

// Transition: card pop
.card-pop-enter-active { transition: all 0.4s cubic-bezier(0.34, 1.56, 0.64, 1); }
.card-pop-leave-active { transition: all 0.2s ease-in; }
.card-pop-enter-from { opacity: 0; transform: translateY(20px) scale(0.9); }
.card-pop-leave-to { opacity: 0; transform: scale(0.9); }

// Staggered entrance
.anim-step, .anim-section { animation: fadeSlideIn 0.4s ease-out both; }
.anim-chip { animation: chipSlideIn 0.3s ease-out both; }

// T1: 对话区自己声明系统字体栈 (⛔ 不改全局 --font-family: 全局以 Noto Sans SC 打头, 改它是另一个决定)
$ai-font-stack: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;

// ==================== Drawer Header ====================
.drawer-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  width: 100%;
  font-family: $ai-font-stack;
}

.drawer-header-left {
  display: flex;
  align-items: center;
  gap: 10px;
}

.scope-badge {
  font-size: 12px;
  color: #7A8599;
  background: #F4F6F9;
  border: 1px solid #EDF2F7;
  border-radius: 10px;
  padding: 2px 10px;
  white-space: nowrap;
  letter-spacing: 0.02em;
}

.tutorial-btn {
  font-size: 13px;
  color: #2D8B57;
  min-height: 32px; // S2: 鼠标按钮 ≥ 32px
  padding: 4px 12px;
  border-radius: 6px;
  transition: all 0.2s;

  &:hover { background: rgba(45, 139, 87, 0.06); }
}

// ==================== Container ====================
.ai-chat-container {
  display: flex;
  flex-direction: column;
  height: calc(100vh - 100px);
  font-family: $ai-font-stack;
}

.chat-area-wrapper {
  display: flex;
  flex-direction: column;
  height: 100%;
}

// ==================== Tutorial Walkthrough ====================
.tutorial-walkthrough {
  flex: 1;
  display: flex;
  flex-direction: column;
  padding: 24px 20px;
}

.progress-section { margin-bottom: 20px; }

.progress-track {
  height: 3px;
  background: #EDF2F7;
  border-radius: 2px;
  overflow: hidden;
  margin-bottom: 12px;
}

.progress-fill {
  height: 100%;
  background: linear-gradient(90deg, #2D8B57, var(--cs-primary));
  border-radius: 2px;
  transition: width 0.4s cubic-bezier(0.34, 1.56, 0.64, 1);
}

.progress-dots {
  display: flex;
  justify-content: center;
  gap: 8px;
}

.progress-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #EDF2F7;
  cursor: pointer;
  transition: all 0.3s;

  &.active {
    background: #2D8B57;
    transform: scale(1.3);
    box-shadow: 0 0 0 3px rgba(45, 139, 87, 0.15);
  }
  &.done { background: #67c23a; }
}

.step-card {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 20px;
}

.step-card-number {
  width: 56px;
  height: 56px;
  border-radius: 50%;
  background: linear-gradient(135deg, #2D8B57, var(--cs-primary));
  color: #fff;
  font-size: 24px;
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 16px;
  box-shadow: 0 4px 16px rgba(45, 139, 87, 0.25);
}

.step-card-title {
  font-size: 20px;
  font-weight: 600;
  color: #1A2332;
  margin-bottom: 8px;
}

.step-card-desc {
  font-size: 14px;
  color: #7A8599;
  text-align: center;
  max-width: 360px;
  line-height: 1.6;
  margin-bottom: 24px;
}

// Step demo mock areas
.step-demo {
  width: 100%;
  max-width: 320px;
  padding: 16px;
  background: #F4F6F9;
  border-radius: 10px;
  border: 1px solid #EDF2F7;
  box-shadow: 0 2px 12px rgba(45, 139, 87, 0.06);
}

.demo-input-mock {
  .demo-label { font-size: 12px; color: #7A8599; margin-bottom: 8px; }
  .demo-typing {
    background: #fff;
    border: 1px solid #EDF2F7;
    border-radius: 8px;
    padding: 10px 12px;
    font-size: 13px;
    color: #1A2332;
  }
  .typing-text { animation: fadeSlideIn 0.6s ease-out both; }
  .typing-cursor { animation: pulse 1s infinite; color: #2D8B57; font-weight: 300; }
}

.demo-chat-mock { display: flex; flex-direction: column; gap: 8px; }

.demo-bubble {
  padding: 8px 12px;
  border-radius: 10px;
  font-size: 12px;
  max-width: 80%;
  animation: fadeSlideIn 0.3s ease-out both;

  &.demo-user {
    background: linear-gradient(135deg, #2D8B57, var(--cs-primary));
    color: #fff;
    align-self: flex-end;
    border-radius: 10px 10px 4px 10px;
    &:nth-child(1) { animation-delay: 0s; }
    &:nth-child(3) { animation-delay: 0.4s; }
  }
  &.demo-ai {
    background: #fff;
    color: #1A2332;
    align-self: flex-start;
    border: 1px solid #EDF2F7;
    border-radius: 10px 10px 10px 4px;
    animation-delay: 0.2s;
  }
}

.demo-preview-mock { display: flex; flex-direction: column; gap: 6px; }

.demo-preview-row {
  display: flex;
  justify-content: space-between;
  padding: 6px 0;
  border-bottom: 1px solid #EDF2F7;
  font-size: 12px;
  animation: fadeSlideIn 0.3s ease-out both;
  &:nth-child(1) { animation-delay: 0s; }
  &:nth-child(2) { animation-delay: 0.1s; }
  &:nth-child(3) { animation-delay: 0.2s; }
}

.demo-pv-label { color: #7A8599; font-weight: 500; }
.demo-pv-value { color: #1A2332; }

.demo-form-mock { display: flex; flex-direction: column; gap: 8px; }

.demo-form-row {
  display: flex; align-items: center; gap: 10px;
  animation: fadeSlideIn 0.3s ease-out both;
  &:nth-child(1) { animation-delay: 0s; }
  &:nth-child(2) { animation-delay: 0.1s; }
  &:nth-child(3) { animation-delay: 0.2s; }
}

.demo-f-label { font-size: 12px; color: #7A8599; width: 60px; flex-shrink: 0; }
.demo-f-input { flex: 1; height: 28px; background: #fff; border: 1px solid #EDF2F7; border-radius: 6px; }
.demo-form-btn {
  margin-top: 4px;
  padding: 6px 0;
  background: linear-gradient(135deg, #2D8B57, var(--cs-primary));
  color: #fff;
  text-align: center;
  border-radius: 6px;
  font-size: 12px;
  animation: fadeSlideIn 0.3s ease-out 0.3s both;
}

.walkthrough-nav {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding-top: 20px;
  border-top: 1px solid #EDF2F7;
}

.skip-btn { font-size: 13px; color: #7A8599 !important; }

// ==================== Tutorial Reference Panel ====================
.tutorial-panel {
  flex: 1;
  overflow-y: auto;
  padding: 20px;
}

.tutorial-title {
  font-size: 18px;
  font-weight: 600;
  color: #1A2332;
  margin-bottom: 20px;
  text-align: center;
  animation: fadeSlideIn 0.3s ease-out both;
}

.tutorial-steps { display: flex; flex-direction: column; gap: 16px; margin-bottom: 28px; }

.tutorial-step { display: flex; gap: 14px; align-items: flex-start; }

.step-number {
  width: 32px;
  height: 32px;
  border-radius: 50%;
  background: linear-gradient(135deg, #2D8B57, var(--cs-primary));
  color: #fff;
  font-size: 14px;
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  box-shadow: 0 2px 8px rgba(45, 139, 87, 0.2);
}

.step-content { flex: 1; padding-top: 2px; }
.step-title { font-size: 15px; font-weight: 600; color: #1A2332; margin-bottom: 4px; }
.step-desc { font-size: 13px; color: #7A8599; line-height: 1.5; }

.tutorial-section { margin-bottom: 24px; }
.tutorial-subtitle { font-size: 14px; font-weight: 600; color: #1A2332; margin-bottom: 12px; }

.tutorial-examples { display: flex; flex-direction: column; gap: 8px; }

.example-card {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 14px;
  background: #F4F6F9;
  border: 1px solid #EDF2F7;
  border-radius: 10px;
  cursor: pointer;
  transition: all 0.25s ease;

  &:hover {
    background: rgba(45, 139, 87, 0.06);
    border-color: rgba(45, 139, 87, 0.2);
    transform: translateX(6px);
    box-shadow: 0 2px 12px rgba(45, 139, 87, 0.08);
  }
}

.example-icon { color: #2D8B57; font-size: 14px; flex-shrink: 0; }
.example-text { font-size: 13px; color: #1A2332; line-height: 1.4; }

.field-list { display: flex; flex-wrap: wrap; gap: 8px; }

.field-tag {
  font-size: 12px;
  padding: 4px 10px;
  border-radius: 6px;
  background: #F4F6F9;
  color: #606266;
  border: 1px solid #EDF2F7;

  &.required {
    background: #fef0f0;
    color: #f56c6c;
    border-color: #fbc4c4;
    font-weight: 500;
  }
  .req-dot { color: #f56c6c; margin-left: 2px; }
}

.field-hint { font-size: 12px; color: #7A8599; margin-top: 8px; }

.tutorial-tip {
  background: linear-gradient(135deg, #fdf6ec, #fefaf3);
  border: 1px solid #faecd8;
  border-radius: 10px;
  padding: 14px 16px;
  margin-bottom: 20px;
}

.tip-title { font-size: 13px; font-weight: 600; color: #e6a23c; margin-bottom: 8px; }
.tip-list {
  margin: 0;
  padding-left: 18px;
  li { font-size: 13px; color: #606266; line-height: 1.8; }
}

.tutorial-bottom { padding-top: 4px; }

// ==================== Welcome Area ====================
.welcome-area {
  // L3: 欢迎语也是助手消息 —— 全宽、左对齐、无头像、无气泡
  display: flex;
  flex-direction: column;
  align-items: stretch;
  padding: 24px 0 20px;
  animation: fadeSlideIn 0.4s ease-out both;
}

.welcome-text { font-size: 16px; line-height: 1.6; font-weight: 600; color: #1A2332; margin-bottom: 6px; }
.welcome-hint { font-size: 13px; color: #7A8599; margin-bottom: 24px; }

.quick-examples {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.quick-example-chip {
  display: flex;
  gap: 10px;
  align-items: center;
  min-height: 40px; // S3: 芯片 ≥ 32px (这里取 40, 示例句子长, 单手好点)
  padding: 10px 14px;
  background: #fff;
  border: 1px solid #EDF2F7;
  border-radius: 10px;
  font-size: 16px;
  color: #1A2332;
  cursor: pointer;
  transition: all 0.25s ease;
  line-height: 1.5;

  &:hover {
    background: rgba(45, 139, 87, 0.04);
    border-color: rgba(45, 139, 87, 0.2);
    color: #2D8B57;
    transform: translateX(4px);
    box-shadow: 0 2px 8px rgba(45, 139, 87, 0.08);
  }
}

.chip-arrow {
  color: #2D8B57;
  flex-shrink: 0;
  font-size: 13px;
  line-height: 1.5;
}

.chip-text { flex: 1; }

// ==================== Chat Messages ====================
.chat-messages {
  flex: 1;
  overflow-y: auto;
  padding: 16px;
  scroll-behavior: smooth;

  // Subtle scrollbar
  &::-webkit-scrollbar { width: 4px; }
  &::-webkit-scrollbar-track { background: transparent; }
  &::-webkit-scrollbar-thumb { background: #ddd; border-radius: 2px; }
  &::-webkit-scrollbar-thumb:hover { background: #bbb; }
}

.chat-message {
  display: flex;
  align-items: flex-start;
}

// S1: 同一轮用户 → 助手 8px, 轮与轮之间 20px
.chat-message.user {
  justify-content: flex-end;
  margin-bottom: 8px;
}

.chat-message.assistant {
  margin-bottom: 20px;
}

// L2: 只有用户消息是浅色气泡, 靠右; 圆角四角 12, 内边距 10px 12px, 最宽 min(78%, 480px)
.user-bubble {
  background: #EEF3F0;
  color: #1A2332;
  text-align: left;
  border-radius: 12px;
  padding: 10px 12px;
  max-width: min(78%, 480px);
  word-break: break-word;
  font-size: 16px;
  line-height: 1.6;

  :deep(p) { margin: 0; }
  :deep(ul), :deep(ol) { padding-left: 20px; margin: 4px 0; }
}

// L1: 助手回答全宽, 没有头像、没有气泡 (无背景 / 边框 / 阴影), 正文直接排在抽屉背景上
.assistant-column {
  width: 100%;
  min-width: 0;
}

.assistant-body {
  width: 100%;
  color: #1A2332;
  word-break: break-word;
  font-size: 16px;
  line-height: 1.6;

  :deep(p) { margin: 0 0 8px; }
  :deep(p:last-child) { margin-bottom: 0; }
  :deep(ul), :deep(ol) { padding-left: 20px; margin: 4px 0; }
  :deep(code) { background: rgba(45, 139, 87, 0.06); padding: 2px 4px; border-radius: 4px; font-size: 13px; }
  :deep(strong) { font-weight: 600; color: #1A2332; }
}

// W2 / H5: 失败 / 超时 —— 明说没有保存任何数据, 并给重试 (按钮 ≥ 32px)
.failed-note {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 8px;
  flex-wrap: wrap;
}

.failed-note-text { font-size: 14px; color: #C45656; }

.retry-btn { min-height: 32px; }

// W1: 骨架屏 —— 3 条, 高 14, 圆角 5, 1.5s 闪烁
.loading-skeleton {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 4px 0;
}

.skeleton-bar {
  display: block;
  height: 14px;
  border-radius: 5px;
  background: linear-gradient(
    90deg,
    var(--el-fill-color, #f0f2f5) 25%,
    var(--el-fill-color-darker, #e6e8eb) 37%,
    var(--el-fill-color, #f0f2f5) 63%
  );
  background-size: 400% 100%;
  animation: aie-skeleton-shimmer 1.5s ease-in-out infinite;
}

.skeleton-caption {
  margin-top: 4px;
  font-size: 13px;
  color: var(--el-text-color-secondary, #909399);
}

@keyframes aie-skeleton-shimmer {
  0% { background-position: 100% 50%; }
  100% { background-position: 0 50%; }
}

// 开了「减少动态效果」时骨架条静止
@media (prefers-reduced-motion: reduce) {
  .skeleton-bar { animation: none; }
}

// ==================== Preview Card ====================
.preview-card {
  margin: 16px 0;
  border: 1px solid #EDF2F7;
  border-radius: 12px;
  overflow: hidden;
  background: #fff;
  box-shadow: 0 4px 16px rgba(45, 139, 87, 0.08);
}

.preview-header {
  padding: 12px 16px;
  background: linear-gradient(135deg, rgba(45, 139, 87, 0.04), rgba(64, 158, 255, 0.06));
  border-bottom: 1px solid #EDF2F7;
  display: flex;
  justify-content: space-between;
  align-items: center;
  .preview-title { font-size: 14px; font-weight: 600; color: #1A2332; }
}

.preview-count {
  font-size: 12px;
  color: #7A8599;
  background: #F4F6F9;
  padding: 2px 8px;
  border-radius: 10px;
}

.preview-body { padding: 4px 16px; }

.preview-row {
  display: flex;
  align-items: flex-start;
  padding: 10px 0;
  border-bottom: 1px solid #F4F6F9;
  font-size: 14px;
  transition: background 0.2s;

  &:last-child { border-bottom: none; }
  &.is-empty { opacity: 0.5; }
}

.preview-label {
  width: 100px;
  flex-shrink: 0;
  color: #7A8599;
  font-weight: 500;
  font-size: 13px;
  .required-star { color: #f56c6c; margin-right: 2px; }
}

.preview-value {
  flex: 1;
  min-width: 0;
  color: #1A2332;
  font-weight: 500;
  font-size: 16px;
  line-height: 1.5;
  overflow-wrap: anywhere; // 抽屉窄时长明细自己换行, 不撑出横向滚动 (G1)
  &.is-array { white-space: pre-line; }
}

.preview-status {
  width: 24px;
  flex-shrink: 0;
  text-align: center;
}

.preview-actions {
  padding: 12px 16px;
  border-top: 1px solid #EDF2F7;
  display: flex;
  gap: 8px;
  justify-content: flex-end;
}

// ==================== Input Area ====================
.chat-input-area {
  padding: 12px 16px;
  border-top: 1px solid #EDF2F7;
  background: #fff;
}

.input-wrapper {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  background: #F4F6F9;
  border: 1px solid #EDF2F7;
  // S4: 圆角 8、单行高 42 (40–44)、内边距左 12、可随内容长高 (autosize 最多 4 行 ≈ 114px, 远低于 200px)
  border-radius: 8px;
  padding: 3px 4px 3px 12px;
  transition: border-color 0.2s, box-shadow 0.2s;

  &:focus-within {
    border-color: rgba(45, 139, 87, 0.3);
    box-shadow: 0 0 0 3px rgba(45, 139, 87, 0.06);
    background: #fff;
  }

  :deep(.el-textarea__inner) {
    background: transparent !important;
    border: none !important;
    box-shadow: none !important;
    padding: 5px 0; // 24px 行高 + 上下 5px = 34px 单行
    font-size: 16px;
    line-height: 24px;
    resize: none;
    min-height: unset !important;
  }
}

.send-btn {
  width: 34px; // S2: ≥ 32px; 外框单行 42px = 34 + 内边距 3×2 + 边框 1×2
  height: 34px;
  border-radius: 8px;
  border: none;
  background: #EDF2F7;
  color: #bbb;
  cursor: not-allowed;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  transition: all 0.25s ease;

  &.active {
    background: linear-gradient(135deg, #2D8B57, var(--cs-primary));
    color: #fff;
    cursor: pointer;
    box-shadow: 0 2px 8px rgba(45, 139, 87, 0.25);

    &:hover {
      transform: scale(1.05);
      box-shadow: 0 4px 12px rgba(45, 139, 87, 0.3);
    }
    &:active { transform: scale(0.95); }
  }
}

.input-hint {
  text-align: center;
  font-size: 12px;
  color: #909399;
  margin-top: 6px;
  letter-spacing: 0.02em;
}
</style>
