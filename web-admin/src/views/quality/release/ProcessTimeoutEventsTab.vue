<script setup lang="ts">
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { translateUnitLabel } from '@/i18n/unitLabels';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * 超时处置 (缺口 14): 超时投料留下的记录 (默认只警告档照常投料后留痕; 工厂开了超时拦截则是被拦下的料)
 * 由质检员复检放行或判不合格, 结论必填。
 *
 * 防呆: Rule 1 对话框写清放行/不合格的后果; Rule 2 标题带批次号; Rule 3 常用结论一点即填;
 * 处置结果不设默认值 —— 放行是食品安全决定, 不让人顺手点确认。错误由请求拦截器常驻提示。
 */
import { computed, onMounted, ref } from 'vue';

import type { CsTableColumn as TableColumn } from '@/types/csTable';
import {
  decideProcessTimeEvent,
  listProcessTimeEventRecords,
  listProcessTimeEvents,
  type ProcessTimeLimitDecision,
  type ProcessTimeLimitEvent,
} from '@/api/processTimeLimit';
import { handleCatchError } from '@/utils/errorToast';
import { displayProcessUnit } from '@/utils/processSheetUnits';
import {
  formatBackendTime,
  isReviewRecord,
  parseBackendTime,
} from '@/utils/processTimeLimit';

const props = defineProps<{ factoryId: string }>();
const emit = defineEmits<{ count: [value: number] }>();

const PROCESS_TIME_START_LABELS = {
  get RAW_RECEIVED() { return t('quality.release.rawReceived'); },
  get RAW_OUTBOUND() { return t('quality.release.rawOutbound'); },
  get THAW_MARKED() { return t('quality.release.thaw'); },
  get OUTPUT_POSTED() { return t('quality.release.posted'); },
  get OUTPUT_REPORTED() { return t('quality.release.reported'); },
  get UPSTREAM_COMPLETED() { return t('quality.release.completed'); },
};
function formatDuration(minutes: number) {
  const h = Math.floor(Math.abs(minutes) / 60);
  const m = Math.abs(minutes) % 60;
  return !h ? t('quality.release.minutes', { m }) : !m ? t('quality.release.hours', { h }) : t('quality.release.duration', { h, m });
}
function recordKindText(item: ProcessTimeLimitEvent) {
  if (item.recordKind === 'WARN_EXCEEDED') return t('quality.release.exceeded');
  return item.recordKind === 'WARN_START_MISSING' ? t('quality.release.noStart') : null;
}
const eventColumns = computed<TableColumn<ProcessTimeLimitEvent>[]>(() => [
  { accessorKey: 'batchNumber', header: t('quality.release.batchNumber') },
  { accessorKey: 'processName', header: t('quality.firstArticle.process') },
  { id: 'limit', header: t('quality.release.timeLimit') },
  { id: 'start', header: t('quality.release.from') },
  { id: 'deadline', header: t('quality.release.deadline') },
  { id: 'overdue', header: t('quality.release.overdueBy') },
  { id: 'qty', header: t('quality.release.overdueQuantity') },
  { id: 'actions', header: t('quality.firstArticle.actions') },
]);
const recordColumns = computed<TableColumn<ProcessTimeLimitEvent>[]>(() => [
  { id: 'result', header: t('quality.release.result') },
  { accessorKey: 'batchNumber', header: t('quality.release.batchNumber') },
  { accessorKey: 'processName', header: t('quality.firstArticle.process') },
  { id: 'qty', header: t('quality.release.overdueQuantity') },
  { accessorKey: 'conclusion', header: t('quality.release.reinspectionResult') },
  { id: 'decidedBy', header: t('quality.release.handledBy') },
  { id: 'decidedAt', header: t('quality.release.handledAt') },
  { id: 'validUntil', header: t('quality.release.releaseValidUntil') },
]);

const loading = ref(false);
const loadError = ref<string | null>(null);
const events = ref<ProcessTimeLimitEvent[]>([]);
const records = ref<ProcessTimeLimitEvent[]>([]);
const loadedAt = ref(Date.now());

const dialogVisible = ref(false);
const submitting = ref(false);
const current = ref<ProcessTimeLimitEvent | null>(null);
const decision = ref<ProcessTimeLimitDecision | null>(null);
const conclusion = ref('');

const RELEASE_PRESETS = computed(() => [t('quality.release.sensoryRecheckPassed'), t('quality.release.coreTemperatureRecheckPassed'), t('quality.release.microbiologicalRecheckPassed')]);
const REJECT_PRESETS = computed(() => [t('quality.release.abnormalOdorOrColor'), t('quality.release.coreTemperatureOutsideLimits'), t('quality.release.microbialLimitsExceeded'), t('quality.release.overdueTooLongDiscard')]);
const conclusionPresets = computed(() => (decision.value === 'REJECTED' ? REJECT_PRESETS.value : RELEASE_PRESETS.value));

const decidedRecords = computed(() => records.value.filter((item) => item.status !== 'OPEN'));

const dialogTitle = computed(() => (current.value
  ? `${t('quality.release.overdueHandling')} — ${current.value.processName ?? t('quality.firstArticle.process')} (${current.value.batchNumber ?? t('quality.release.batchNumberMissing')})`
  : t('quality.release.overdueHandling')));

const decisionTip = computed(() => {
  const item = current.value;
  if (!item || !decision.value) return '';
  if (decision.value === 'RELEASED') {
    if (item.recordKind === 'WARN_START_MISSING') return t('quality.release.reviewStart');
    return item.recheckValidMinutes == null
      ? t('quality.release.noTimeLimitAppliesAfterRelease')
      : t('quality.release.useWithinAfterReleaseANew', { v0: formatDuration(item.recheckValidMinutes) });
  }
  if (isReviewRecord(item)) return t('quality.release.reviewReject');
  return item.targetType === 'SEMI_FINISHED'
    ? t('quality.release.rejectionRemovesTheOverdueQuantityFrom', { v0: qty(item) })
    : t('quality.release.rejectionMarksTheEntireBatchAs');
});

const submitDisabledReason = computed(() => {
  if (!decision.value) return t('quality.release.selectADecision');
  if (!conclusion.value.trim()) return t('quality.release.enterTheReinspectionResult');
  return null;
});

function qty(item: ProcessTimeLimitEvent): string {
  return item.expiredQuantity == null
    ? '—'
    : `${Number(item.expiredQuantity)} ${translateUnitLabel(displayProcessUnit(item.unit))}`.trim();
}

function overdueText(item: ProcessTimeLimitEvent): string {
  const deadline = parseBackendTime(item.deadlineAt);
  if (deadline == null) return '—';
  return formatDuration(Math.max(0, Math.ceil((loadedAt.value - deadline) / 60000)));
}

function startText(item: ProcessTimeLimitEvent): string {
  return `${formatBackendTime(item.startAt)}（${PROCESS_TIME_START_LABELS[item.startEvent] ?? item.startEvent}）`;
}

async function reload(): Promise<void> {
  if (!props.factoryId) return;
  loading.value = true;
  loadError.value = null;
  try {
    const [open, recent] = await Promise.all([
      listProcessTimeEvents(props.factoryId),
      listProcessTimeEventRecords(props.factoryId),
    ]);
    if (!open.success || !recent.success) {
      loadError.value = open.message || recent.message || t('quality.release.failedToLoadOverdueItems');
      return;
    }
    events.value = Array.isArray(open.data) ? open.data : [];
    records.value = Array.isArray(recent.data) ? recent.data : [];
    loadedAt.value = Date.now();
    emit('count', events.value.length);
  } catch (e) {
    loadError.value = t('quality.release.failedToLoadOverdueItemsSelect');
    handleCatchError(e, t('quality.release.failedToLoadOverdueItems'));
  } finally {
    loading.value = false;
  }
}

function openDecision(item: ProcessTimeLimitEvent): void {
  current.value = item;
  decision.value = null;
  conclusion.value = '';
  dialogVisible.value = true;
}

function applyPreset(text: string): void {
  const cur = conclusion.value.trim();
  if (cur.includes(text)) return;
  conclusion.value = cur ? `${cur}；${text}` : text;
}

async function submitDecision(): Promise<void> {
  const item = current.value;
  if (!item || !decision.value || submitDisabledReason.value) return;
  submitting.value = true;
  try {
    const res = await decideProcessTimeEvent(props.factoryId, item.id, {
      decision: decision.value,
      conclusion: conclusion.value.trim(),
    });
    if (res.success) {
      ElMessage.success(`${res.message || t('quality.release.handled')} ${item.batchNumber ?? ''}`.trim());
      dialogVisible.value = false;
      await reload();
    }
  } catch (e) {
    handleCatchError(e, t('quality.release.submissionFailedTryAgain'));
    await reload();
    // 别人已处置过: 这条不在清单里了, 对话框留着只能再失败一次
    if (!events.value.some((event) => event.id === item.id)) dialogVisible.value = false;
  } finally {
    submitting.value = false;
  }
}

onMounted(() => { void reload(); });

defineExpose({ reload });
</script>

<template>
  <div data-testid="timeout-events-tab">
    <UAlert v-if="loadError" :title="loadError" color="error" variant="subtle" icon="i-lucide-circle-alert" class="mb" />
    <section class="cs-card mb">
      <UTable :data="events" :columns="eventColumns" :loading="loading" data-testid="timeout-events-table" class="cs-table">
        <template #empty>{{ t('quality.release_processtimeouteventstab.text_a567e0a64518') }}</template>
        <template #limit-cell="{ row }">{{ formatDuration(row.original.limitMinutes) }}</template>
        <template #start-cell="{ row }">{{ startText(row.original) }}</template>
        <template #deadline-cell="{ row }">{{ formatBackendTime(row.original.deadlineAt) }}</template>
        <template #overdue-cell="{ row }">{{ overdueText(row.original) }}</template>
        <template #qty-cell="{ row }"><span class="num">{{ qty(row.original) }}</span></template>
        <template #actions-cell="{ row }">
          <UButton size="xs" :data-testid="`timeout-decide-${row.original.id}`" @click="openDecision(row.original)">{{ t('quality.release_processtimeouteventstab.action_7df85adf25ec') }}</UButton>
        </template>
      </UTable>
    </section>

    <h4 class="section-title">{{ t('quality.release_processtimeouteventstab.text_df0663cd7c5d') }}</h4>
    <section class="cs-card">
      <UTable :data="decidedRecords" :columns="recordColumns" data-testid="timeout-records-table" class="cs-table">
        <template #empty>{{ t('quality.release_processtimeouteventstab.text_9624bb1c1278') }}</template>
        <template #result-cell="{ row }">
          <UBadge :color="row.original.status === 'RELEASED' ? 'success' : 'error'" variant="soft">
            {{ row.original.status === 'RELEASED' ? t('quality.release_processtimeouteventstab.text_6c73e373c39b') : t('quality.release_processtimeouteventstab.text_ed42a290dbe5') }}
          </UBadge>
        </template>
        <template #qty-cell="{ row }"><span class="num">{{ qty(row.original) }}</span></template>
        <template #decidedBy-cell="{ row }">{{ row.original.decidedByName || '—' }}</template>
        <template #decidedAt-cell="{ row }">{{ formatBackendTime(row.original.decidedAt) }}</template>
        <template #validUntil-cell="{ row }">{{ row.original.status === 'RELEASED' ? formatBackendTime(row.original.validUntil) : '—' }}</template>
      </UTable>
    </section>

    <UModal v-model:open="dialogVisible" :title="dialogTitle" :description="t('quality.release_processtimeouteventstab.description_39b782417bc3')" :dismissible="false" :ui="{ content: 'max-w-[520px]', description: 'sr-only' }">
      <template #body>
        <template v-if="current">
          <dl class="desc mb">
            <dt>{{ t('quality.release_processtimeouteventstab.text_cb5386f1a98a') }}</dt><dd>{{ current.batchNumber || '—' }}</dd>
            <dt>{{ t('quality.release_processtimeouteventstab.text_6e9bfed34bd0') }}</dt><dd>{{ current.processName || '—' }} · {{ formatDuration(current.limitMinutes) }}</dd>
            <dt>{{ t('quality.release_processtimeouteventstab.text_e512cf016f96') }}</dt><dd>{{ overdueText(current) }} {{ t('quality.release_processtimeouteventstab.text_082ad7d1e2e5') }} {{ qty(current) }}</dd>
            <template v-if="recordKindText(current)">
              <dt>{{ t('quality.release_processtimeouteventstab.text_8f6363220575') }}</dt><dd data-testid="timeout-record-kind">{{ recordKindText(current) }}</dd>
            </template>
          </dl>
          <UFormField :label="t('quality.release_processtimeouteventstab.label_1d9d3b442b41')" required>
            <div class="radios">
              <label class="radio" data-testid="timeout-decision-released"><input v-model="decision" type="radio" value="RELEASED"> {{ t('quality.release_processtimeouteventstab.text_6c73e373c39b') }}</label>
              <label class="radio" data-testid="timeout-decision-rejected"><input v-model="decision" type="radio" value="REJECTED"> {{ t('quality.release_processtimeouteventstab.text_ed42a290dbe5') }}</label>
            </div>
            <div v-if="decisionTip" class="form-tip">{{ decisionTip }}</div>
          </UFormField>
          <UFormField :label="t('quality.release_processtimeouteventstab.label_cd1ba7532fe7')" required class="mt-3">
            <div class="presets">
              <UButton
                v-for="p in conclusionPresets"
                :key="p"
                size="xs"
                variant="outline"
                :color="decision === 'REJECTED' ? 'error' : 'success'"
                @click="applyPreset(p)"
              >{{ p }}</UButton>
            </div>
            <UTextarea
              v-model="conclusion"
              :rows="3"
              :maxlength="2000"
              :placeholder="t('quality.release_processtimeouteventstab.placeholder_cc2511996f19')"
              class="w-full"
              data-testid="timeout-conclusion"
            />
          </UFormField>
        </template>
      </template>
      <template #footer>
        <span v-if="submitDisabledReason" class="disabled-reason">{{ submitDisabledReason }}</span>
        <UButton color="neutral" variant="outline" @click="dialogVisible = false">{{ t('quality.release_processtimeouteventstab.action_2cd0f3be8738') }}</UButton>
        <UButton :loading="submitting" :disabled="!!submitDisabledReason" data-testid="timeout-decision-submit" @click="submitDecision">{{ t('quality.release_processtimeouteventstab.action_1487d2fa792b') }}</UButton>
      </template>
    </UModal>
  </div>
</template>

<style scoped>
.mb { margin-bottom: var(--cs-space-3); }
.section-title { margin: var(--cs-space-4) 0 var(--cs-space-2); color: var(--cs-text); font-size: var(--cs-type-section); font-weight: 600; }
.desc { display: grid; grid-template-columns: 96px 1fr; margin: 0; border: 1px solid var(--cs-border); border-radius: var(--cs-radius); font-size: var(--cs-font); }
.desc dt, .desc dd { margin: 0; padding: 6px 10px; border-bottom: 1px solid var(--cs-border); }
.desc dt { background: var(--cs-surface-subtle); color: var(--cs-muted); }
.desc dt:nth-last-of-type(1), .desc dd:last-of-type { border-bottom: 0; }
.radios { display: flex; gap: var(--cs-space-5); }
.radio { display: inline-flex; align-items: center; gap: 6px; cursor: pointer; color: var(--cs-text); }
.radio input { accent-color: var(--cs-primary); }
.form-tip { margin-top: 4px; color: var(--cs-muted); font-size: var(--cs-font-small); line-height: 1.5; }
.presets { display: flex; flex-wrap: wrap; gap: var(--cs-space-2); margin-bottom: var(--cs-space-2); }
.disabled-reason { margin-right: auto; color: var(--cs-danger); font-size: var(--cs-font-small); }
</style>
