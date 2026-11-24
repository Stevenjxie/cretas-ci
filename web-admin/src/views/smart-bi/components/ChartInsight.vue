<template>
  <!--
    ChartInsight.vue — U2 display component (2026-06-10, updated gold-wire).
    G4 (2026-06-11): 👍/👎 feedback buttons — only for Tier 2 insights that carry input_hash.

    Props:
      insight:    InsightResult | null  — null + !loading → renders nothing (honest-null)
      depth:      'concise' | 'detailed'
                  concise  = finding line only
                  detailed = finding + implication + suggestion (all present)
      loading:    boolean (optional) — when true and no insight yet, shows loading placeholder
      factory-id: string (optional) — required for feedback submission; if absent, buttons hidden

  -->

  <!-- Loading state: no insight yet, Tier 2 in flight -->
  <div v-if="!progressive && loading && !insight" class="chart-insight-loading">
    <span class="loading-dot" aria-hidden="true"></span>
    {{ localize('common.chartinsight.text_be149ef1d0f0') }}
  </div>

  <!-- Insight present -->
  <div v-else-if="insight || progressive" class="chart-insight-container"
    :class="{ 'chart-insight-progressive': progressive }"
    :aria-busy="progressive ? loading : undefined" :aria-live="progressive ? 'polite' : undefined">
    <div class="chart-insight-body">
      <template v-if="insight">
        <div class="chart-insight-finding">{{ insight.finding }}</div>
        <div v-if="depth === 'detailed' && insight.implication" class="chart-insight-implication">
          {{ insight.implication }}
        </div>
        <div v-if="depth === 'detailed' && insight.suggestion" class="chart-insight-suggestion">
          <span class="suggestion-prefix">{{ localize('common.chartinsight.text_98f7c0340484') }}</span>{{ insight.suggestion }}
        </div>
      </template>
      <div v-else-if="loading" class="chart-insight-skeleton" aria-hidden="true"><span /><span /></div>
      <p v-if="progressive && (loading || statusText)" class="chart-insight-status" role="status">
        {{ loading ? (insight ? localize('common.chartinsight.text_3054d0ac447e') : localize('common.chartinsight.text_142d24418727')) : statusText }}
      </p>
    </div>

    <!--
      G4: 👍/👎 feedback buttons.
      Only rendered when:
        1. The insight carries an input_hash (Tier 2 corpus row).
        2. factoryId prop is provided.
      Hidden after voting; shows "感谢反馈" confirmation briefly.
    -->
    <div
      v-if="canVote"
      class="chart-insight-feedback"
      role="group"
      :aria-label="localize('common.chartinsight.aria_label_0881b7aaea2c')"
    >
      <template v-if="voteState === 'idle'">
        <button
          class="feedback-btn feedback-btn--up"
          :title="localize('common.chartinsight.title_28030e690447')"
          :aria-label="localize('common.chartinsight.aria_label_604f4eb6ca84')"
          @click="handleVote('up')"
        >👍</button>
        <button
          class="feedback-btn feedback-btn--down"
          :title="localize('common.chartinsight.title_2fe76bc90a8b')"
          :aria-label="localize('common.chartinsight.aria_label_be4cbcd9a704')"
          @click="handleVote('down')"
        >👎</button>
      </template>
      <span v-else-if="voteState === 'submitting'" class="feedback-ack">…</span>
      <span v-else-if="voteState === 'done'" class="feedback-ack">{{ localize('common.chartinsight.text_372574f8559a') }}</span>
      <span v-if="voteFailed" class="feedback-ack" role="status">{{ localize('common.chartinsight.text_e0ba9a7f4ff3') }}</span>
    </div>

    <!--
      Async slot for Tier 2 fill (future: parent passes Tier 2 insight here).
      When Tier 1 is present this slot is still available for richer overlay.
    -->
    <slot name="tier2" />
  </div>

  <!--
    When insight is null and not loading: render nothing (honest-null).
    Async slot still available for parent-managed content.
  -->
  <template v-else>
    <slot name="tier2" />
  </template>
</template>

<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { computed, ref, watch } from 'vue';
import type { InsightResult } from './chartInsight';
import { submitInsightFeedback } from './chartInsight';

const { t: localize } = useT();

const props = withDefaults(
  defineProps<{
    /** Tier 1/2 insight; null + !loading → renders nothing (honest-null) */
    insight: InsightResult | null;
    /**
     * 'concise' = finding only (default, for inline chart usage)
     * 'detailed' = finding + implication + suggestion
     */
    depth?: 'concise' | 'detailed';
    /**
     * When true and insight is null: show "AI 洞察生成中…" placeholder.
     * Set to true while fetchTier2Insight is in flight.
     */
    loading?: boolean;
    /**
     * G4: JWT-matching factory ID, required for feedback submission.
     * When absent or insight has no input_hash, feedback buttons are hidden.
     */
    factoryId?: string;
    progressive?: boolean;
    statusText?: string;
  }>(),
  {
    depth: 'concise',
    loading: false,
    factoryId: '',
  },
);

// G4: feedback state machine — idle → submitting → done
type VoteState = 'idle' | 'submitting' | 'done';
const voteState = ref<VoteState>('idle');
const voteFailed = ref(false);
let voteRevision = 0;
watch([() => props.factoryId, () => props.insight?.input_hash, () => props.insight?.cacheToken], () => {
  voteRevision++;
  voteState.value = 'idle';
  voteFailed.value = false;
});

/** Only show feedback buttons when the insight has a corpus key and we have a factoryId */
const canVote = computed<boolean>(
  () => !props.loading && !!(props.insight?.input_hash && props.factoryId),
);

async function handleVote(vote: 'up' | 'down'): Promise<void> {
  if (voteState.value !== 'idle') return;  // prevent double-submit
  if (!props.insight?.input_hash || !props.factoryId) return;

  const revision = voteRevision;
  voteState.value = 'submitting';
  voteFailed.value = false;
  const sent = await submitInsightFeedback(props.insight.input_hash, vote, props.factoryId, props.insight.cacheToken);
  if (revision === voteRevision) {
    voteState.value = sent ? 'done' : 'idle';
    voteFailed.value = !sent;
  }
}
</script>

<style scoped>
/* Loading placeholder */
.chart-insight-loading {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  margin-top: 4px;
  font-size: 12px;
  color: #909399;
  font-style: italic;
}

.loading-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background-color: #c0c4cc;
  display: inline-block;
  animation: blink 1.2s infinite;
}

@keyframes blink {
  0%, 80%, 100% { opacity: 1; }
  40% { opacity: 0.2; }
}

/* Insight container */
.chart-insight-container {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 6px 10px;
  margin-top: 4px;
  background: linear-gradient(135deg, #f0f7ff 0%, #f6f9ff 100%);
  border-left: 3px solid var(--cs-primary);
  border-radius: 0 6px 6px 0;
  font-size: 13px;
  line-height: 1.5;
  color: #4a5568;
}

.chart-insight-body {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}

.chart-insight-finding {
  color: #2d3748;
  font-weight: 500;
}

.chart-insight-implication {
  margin-top: 3px;
  color: #4a5568;
  font-size: 12px;
}

.chart-insight-suggestion {
  margin-top: 3px;
  color: #718096;
  font-size: 12px;
}

.suggestion-prefix {
  font-weight: 600;
  color: #4a9f6e;
}

.chart-insight-progressive {
  position: relative;
  display: block;
  box-sizing: border-box;
  min-height: 10rem;
  padding: 10px 12px 40px;
  font-size: 16px;
  line-height: 1.5;
}

.chart-insight-progressive :is(.chart-insight-implication, .chart-insight-suggestion) {
  font-size: 14px;
}

.chart-insight-progressive .chart-insight-feedback {
  position: absolute;
  inset-inline-end: 12px;
  bottom: 4px;
}

.chart-insight-progressive .feedback-btn {
  min-width: 32px;
  min-height: 32px;
}

.chart-insight-status {
  margin: 4px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

.chart-insight-skeleton {
  display: grid;
  gap: 8px;
  margin-block: 5px 8px;
}

.chart-insight-skeleton span {
  width: min(72%, 320px);
  height: 12px;
  border-radius: 4px;
  background: var(--el-fill-color);
  animation: blink 1.5s infinite;
}

.chart-insight-skeleton span:last-child {
  width: min(48%, 220px);
}

@media (prefers-reduced-motion: reduce) {
  .chart-insight-skeleton span { animation: none; }
}

/* G4: feedback buttons */
.chart-insight-feedback {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
  flex-shrink: 0;
}

.feedback-btn {
  background: none;
  border: none;
  cursor: pointer;
  font-size: 13px;
  line-height: 1;
  padding: 2px 3px;
  border-radius: 4px;
  opacity: 0.55;
  transition: opacity 0.15s, background 0.15s;
}

.feedback-btn:hover {
  opacity: 1;
  background: rgba(0, 0, 0, 0.06);
}

.feedback-ack {
  font-size: 12px;
  color: #909399;
  white-space: nowrap;
}
</style>
