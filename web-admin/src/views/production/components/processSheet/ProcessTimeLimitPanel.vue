<script setup lang="ts">
import { CompatDatePicker, CompatDialog, CompatForm, CompatFormItem, CompatOption, CompatSelect, CompatTag } from '@/components/compat';
import { ElMessage, ElMessageBox } from 'element-plus';

import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
/**
 * 缺口 14 工序时限: 这道工序可选来源还能放多久, 以及登记解冻 / 冷藏。
 * 这里只显示和登记; 能不能投料由后端在保存时判定 (409 原话由请求拦截器常驻提示)。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';

import {
  endProcessTimeMark,
  forceReleaseStartMissing,
  getPlanTimeLimits,
  startProcessTimeMark,
  timeLimitOwnershipNotice,
  type ProcessTimeLimitStatus,
} from '@/api/processTimeLimit';
import type { WorkflowPortDescriptor } from '@/api/processSheet';
import { handleCatchError } from '@/utils/errorToast';
import { displayProcessUnit } from '@/utils/processSheetUnits';
import {
  TIME_LIMIT_STATE_TAGS,
  crossedDeadline,
  hasPartialExpiry,
  parseBackendTime,
  remainingMinutesAt,
  remainingText,
  timeLimitBlocks,
  timeLimitWarns,
} from '@/utils/processTimeLimit';

const props = defineProps<{
  factoryId: string;
  planId: string;
  processOrder: number;
  /** 本工序的投入端口: 冷藏按钮看端口配置里有没有 pauseCodes。 */
  inputPorts: WorkflowPortDescriptor[];
}>();

const rows = ref<ProcessTimeLimitStatus[]>([]);
const loadFailed = ref(false);
/** 缺口 16: 本计划归属判不出时后端给的原因 (在制品/半成品没列出来的原因)。 */
const ownershipNotice = ref<string | null>(null);
const nowMs = ref(Date.now());
const busyKey = ref<string | null>(null);
/** 已为哪些截止时间重新问过后端: 手机/电脑时钟不准时不至于每分钟都问一遍。 */
const recheckedDeadlines = new Set<string>();
let loadSeq = 0;
let timer: ReturnType<typeof setInterval> | null = null;

const pausablePortIds = computed(() => new Set(props.inputPorts
  .filter((port) => port.timeLimit?.pauseCodes?.includes('COLD_STORAGE'))
  .map((port) => port.workflowPortId)));

const stateLabels = {
  NOT_STARTED: 'production.process_time_limit_panel.state_not_started',
  START_MISSING: 'production.process_time_limit_panel.state_start_missing',
  OK: 'production.process_time_limit_panel.state_ok',
  WARNING: 'production.process_time_limit_panel.state_warning',
  EXPIRED: 'production.process_time_limit_panel.state_expired',
  RELEASED: 'production.process_time_limit_panel.state_released',
} as const;
function stateLabel(row: ProcessTimeLimitStatus): string {
  return t(timeLimitWarns(row) && row.state === 'START_MISSING'
    ? 'production.process_time_limit_panel.state_start_missing_warning'
    : stateLabels[row.state]);
}

const targetKey = (row: ProcessTimeLimitStatus) => `${row.targetType}:${row.targetId}`;
const rowKey = (row: ProcessTimeLimitStatus) => `${row.workflowPortId ?? ''}:${targetKey(row)}`;
const timeText = (row: ProcessTimeLimitStatus) => remainingText(remainingMinutesAt(row, nowMs.value));
const qty = (value: number | null, row: ProcessTimeLimitStatus) =>
  `${Number(value ?? 0)} ${displayProcessUnit(row.unit)}`.trim();

function canPause(row: ProcessTimeLimitStatus): boolean {
  return pausablePortIds.value.has(row.workflowPortId ?? '') && !row.paused
    && (row.state === 'OK' || row.state === 'WARNING');
}

async function reload(): Promise<void> {
  const seq = ++loadSeq;
  try {
    const res = await getPlanTimeLimits(props.factoryId, props.planId, props.processOrder);
    if (seq !== loadSeq) return;
    if (res.success && Array.isArray(res.data)) {
      rows.value = res.data;
      ownershipNotice.value = timeLimitOwnershipNotice(res);
      loadFailed.value = false;
      nowMs.value = Date.now();
    } else {
      loadFailed.value = true;
    }
  } catch {
    if (seq === loadSeq) loadFailed.value = true;
  }
}

async function runMark(row: ProcessTimeLimitStatus, action: () => Promise<void>): Promise<void> {
  busyKey.value = rowKey(row);
  try {
    await action();
  } catch (e) {
    handleCatchError(e, t('production.process_time_limit_panel.text_fc43cdb977a5'));
  } finally {
    busyKey.value = null;
    await reload();
  }
}

async function startThaw(row: ProcessTimeLimitStatus): Promise<void> {
  const batch = row.batchNumber ?? t('production.process_time_limit_panel.text_5a4dd048e270');
  try {
    await ElMessageBox.confirm(
      t('production.process_time_limit_panel.text_0e510524d5e5'),
      t('production.process_time_limit_panel.text_d1962a964276', { value1: String(batch) }),
      { type: 'warning', confirmButtonText: t('production.process_time_limit_panel.text_8ef1e6841871'), cancelButtonText: t('production.process_time_limit_panel.text_2cd0f3be8738') },
    );
  } catch {
    return;
  }
  await runMark(row, async () => {
    await startProcessTimeMark(props.factoryId, {
      targetType: row.targetType, targetId: row.targetId, kind: 'START', code: 'THAW',
    });
  });
}

// 纪律排查 A13: 解冻开始可补登实际时间 (要原因并留痕; 最多往前补多久由本厂配置, 超出时服务端说明上限)
const backfillRow = ref<ProcessTimeLimitStatus | null>(null);
const backfillAt = ref<string>('');
const backfillReason = ref('');
/** 防呆 Rule 3: 常用原因可选, 也允许直接输入。 */
const backfillReasons = computed(() => [
  { value: '开始解冻时忘了当场登记', label: t('production.process_time_limit_panel.backfill_reason_858985e30328') },
  { value: '交接班漏登', label: t('production.process_time_limit_panel.backfill_reason_5d1800ee3d52') },
  { value: '设备或网络故障当时登记不了', label: t('production.process_time_limit_panel.backfill_reason_2e53b08bd363') },
]);
const backfillVisible = computed({
  get: () => backfillRow.value !== null,
  set: (open: boolean) => { if (!open) backfillRow.value = null; },
});
const backfillDisabledReason = computed(() => {
  if (!backfillAt.value) return t('production.process_time_limit_panel.text_b5d726d4c713');
  // 补登时间是工厂本地时间 (东八区, 与后端 LocalDateTime 同口径), ⛔ 不用 new Date(字符串) 按浏览器时区解析
  const at = parseBackendTime(backfillAt.value);
  if (at === null) return t('production.process_time_limit_panel.text_b5d726d4c713');
  if (at > Date.now()) return t('production.process_time_limit_panel.text_87c577d88a96');
  if (!backfillReason.value.trim()) return t('production.process_time_limit_panel.text_88f3c932a3bc');
  return '';
});

function openBackfill(row: ProcessTimeLimitStatus): void {
  backfillRow.value = row;
  backfillAt.value = '';
  backfillReason.value = '';
}

async function submitBackfill(): Promise<void> {
  const row = backfillRow.value;
  if (!row || backfillDisabledReason.value) return;
  const startedAt = backfillAt.value;
  const reason = backfillReason.value.trim();
  backfillRow.value = null;
  await runMark(row, async () => {
    await startProcessTimeMark(props.factoryId, {
      targetType: row.targetType, targetId: row.targetId, kind: 'START', code: 'THAW',
      startedAt, backfillReason: reason,
    });
  });
}

// B323: 拦截档算不出起算时间 (START_MISSING) 时, 有生产编辑权限的人可填原因强制放行 (服务端校验权限并留痕);
// 只放缺起算时间、已在库的部分, 已超时的料仍走质检复检放行。只警告档本来就能投, 不显示。
const forceRow = ref<ProcessTimeLimitStatus | null>(null);
const forceReason = ref('');
const forceVisible = computed({
  get: () => forceRow.value !== null,
  set: (open: boolean) => { if (!open) forceRow.value = null; },
});
const forceDisabledReason = computed(() =>
  forceReason.value.trim() ? '' : t('production.process_time_limit_panel.force_release_reason_required_c69ef6e0ad60'));

function canForceRelease(row: ProcessTimeLimitStatus): boolean {
  return row.state === 'START_MISSING' && timeLimitBlocks(row) && !!row.workflowPortId;
}

function openForceRelease(row: ProcessTimeLimitStatus): void {
  forceRow.value = row;
  forceReason.value = '';
}

async function submitForceRelease(): Promise<void> {
  const row = forceRow.value;
  if (!row || forceDisabledReason.value || !row.workflowPortId) return;
  const reason = forceReason.value.trim();
  const workflowPortId = row.workflowPortId;
  forceRow.value = null;
  busyKey.value = rowKey(row);
  try {
    await forceReleaseStartMissing(props.factoryId, {
      targetType: row.targetType, targetId: row.targetId, workflowPortId, planId: props.planId, reason,
    });
    ElMessage.success(t('production.process_time_limit_panel.force_release_done_dbaecd7554cb'));
  } catch (e) {
    handleCatchError(e, t('production.process_time_limit_panel.force_release_failed_1f9ea47b497d'));
  } finally {
    busyKey.value = null;
    await reload();
  }
}

function startCold(row: ProcessTimeLimitStatus): Promise<void> {
  return runMark(row, async () => {
    await startProcessTimeMark(props.factoryId, {
      targetType: row.targetType, targetId: row.targetId, kind: 'PAUSE', code: 'COLD_STORAGE',
    });
  });
}

function endCold(row: ProcessTimeLimitStatus): Promise<void> {
  const markId = row.pauseMarkId;
  if (markId == null) return Promise.resolve();
  return runMark(row, async () => {
    await endProcessTimeMark(props.factoryId, markId);
  });
}

function tick(): void {
  nowMs.value = Date.now();
  const due = rows.value.filter((row) => crossedDeadline(row, nowMs.value)
    && !recheckedDeadlines.has(`${rowKey(row)}:${row.deadlineAt}`));
  if (due.length === 0) return;
  due.forEach((row) => recheckedDeadlines.add(`${rowKey(row)}:${row.deadlineAt}`));
  void reload();
}

watch(() => [props.factoryId, props.planId, props.processOrder], () => { void reload(); });

onMounted(() => {
  void reload();
  timer = setInterval(tick, 60_000);
});
onBeforeUnmount(() => {
  if (timer) clearInterval(timer);
});

defineExpose({ reload });
</script>

<template>
  <section
    v-if="rows.length > 0 || loadFailed || ownershipNotice"
    class="time-limit-panel"
    data-testid="process-time-limit-panel"
    :aria-label="t('production.process_time_limit_panel.aria_label_1b86fde19db3')"
  >
    <div class="time-limit-title">
      <strong>{{ t('production.process_time_limit_panel.text_1b86fde19db3') }}</strong>
      <span class="time-limit-sub">{{ t('production.process_time_limit_panel.text_ef16a7e8249f') }}</span>
    </div>
    <p v-if="loadFailed" class="time-limit-failed" data-testid="time-limit-load-failed">
      {{ t('production.process_time_limit_panel.text_fb4247eb23a8') }}
      <UButton variant="link" color="primary" size="sm" @click="reload">{{ t('production.process_time_limit_panel.text_df7392cc96be') }}</UButton>
    </p>
    <p v-if="ownershipNotice" class="time-limit-owner-notice" data-testid="time-limit-owner-notice">
      {{ ownershipNotice }}
    </p>
    <table v-if="rows.length > 0" class="time-limit-table">
      <thead>
        <tr><th>{{ t('production.process_time_limit_panel.text_620226469b1a') }}</th><th>{{ t('production.process_time_limit_panel.text_6320b4a8722a') }}</th><th>{{ t('production.process_time_limit_panel.text_8b6ff498515b') }}</th><th>{{ t('production.process_time_limit_panel.text_4262c45dc797') }}</th><th>{{ t('production.process_time_limit_panel.text_ed31fbb483ee') }}</th></tr>
      </thead>
      <tbody>
        <tr v-for="row in rows" :key="rowKey(row)" data-testid="time-limit-row">
          <td>{{ row.batchNumber || '—' }}</td>
          <td>
            <CompatTag :type="timeLimitWarns(row) ? 'warning' : TIME_LIMIT_STATE_TAGS[row.state]" size="small" data-testid="time-limit-state">
              {{ stateLabel(row) }}
            </CompatTag>
          </td>
          <td data-testid="time-limit-remaining">{{ timeText(row) ?? '—' }}</td>
          <td>
            <div v-if="row.reason">{{ row.reason }}</div>
            <div v-if="hasPartialExpiry(row)" data-testid="time-limit-partial">
              <template v-if="timeLimitBlocks(row)">
                {{ t('production.process_time_limit_panel.time_partial_04ad46b71ab6', { available: qty(row.drawableQuantity, row), expired: qty(row.expiredQuantity, row) }) }}
              </template>
              <template v-else>
                {{ t('production.process_time_limit_panel.time_partial_warning_3cbae6fbbd35', { available: qty(row.drawableQuantity, row), expired: qty(row.expiredQuantity, row) }) }}
              </template>
            </div>
          </td>
          <td class="time-limit-actions">
            <UButton
              v-if="row.state === 'START_MISSING'"
              size="sm"
              color="primary"
              :loading="busyKey === rowKey(row)"
              data-testid="time-limit-start-thaw"
              @click="startThaw(row)"
            >{{ t('production.process_time_limit_panel.text_8ef1e6841871') }}</UButton>
            <UButton
              v-if="row.state === 'START_MISSING'"
              size="sm"
              variant="link"
              color="primary"
              :disabled="busyKey === rowKey(row)"
              data-testid="time-limit-backfill-thaw"
              @click="openBackfill(row)"
            >{{ t('production.process_time_limit_panel.text_6592a931c851') }}</UButton>
            <UButton
              v-if="canForceRelease(row)"
              size="sm"
              variant="link"
              color="warning"
              :disabled="busyKey === rowKey(row)"
              data-testid="time-limit-force-release"
              @click="openForceRelease(row)"
            >{{ t('production.process_time_limit_panel.force_release_60a7c02af7e6') }}</UButton>
            <UButton color="neutral" variant="outline"
              v-if="canPause(row)"
              size="sm"
              :loading="busyKey === rowKey(row)"
              data-testid="time-limit-start-cold"
              @click="startCold(row)"
            >{{ t('production.process_time_limit_panel.text_419b2a922a89') }}</UButton>
            <UButton
              v-if="row.paused && row.pauseMarkId != null"
              size="sm"
              color="primary"
              :loading="busyKey === rowKey(row)"
              data-testid="time-limit-end-cold"
              @click="endCold(row)"
            >{{ t('production.process_time_limit_panel.text_b0cfec1f9f6f') }}</UButton>
          </td>
        </tr>
      </tbody>
    </table>
      <CompatDialog
      v-model="backfillVisible"
      :title="t('production.process_time_limit_panel.backfill_title_d4110b24e997', { value1: backfillRow?.batchNumber ?? t('production.process_time_limit_panel.fallback_batch_5a4dd048e270') })"
      width="420px"
      append-to-body
      data-testid="time-limit-backfill-dialog"
    >
      <p class="time-limit-backfill-tip">
        {{ t('production.process_time_limit_panel.text_c2b18e4f4f7d') }}
      </p>
      <CompatForm label-position="top">
        <CompatFormItem :label="t('production.process_time_limit_panel.label_90ab32d22728')" required>
          <CompatDatePicker
            v-model="backfillAt"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ss"
            format="MM-DD HH:mm"
            :placeholder="t('production.process_time_limit_panel.placeholder_3b8e6032ab48')"
            :disabled-date="(d: Date) => d.getTime() > Date.now() + 86_400_000"
            style="width: 100%"
            data-testid="time-limit-backfill-at"
          />
        </CompatFormItem>
        <CompatFormItem :label="t('production.process_time_limit_panel.label_b07435822604')" required>
          <CompatSelect
            v-model="backfillReason"
            filterable
            allow-create
            default-first-option
            :placeholder="t('production.process_time_limit_panel.placeholder_561108e7f154')"
            style="width: 100%"
            data-testid="time-limit-backfill-reason"
          >
            <CompatOption v-for="r in backfillReasons" :key="r.value" :label="r.label" :value="r.value" />
          </CompatSelect>
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <span v-if="backfillDisabledReason" class="time-limit-backfill-tip">{{ backfillDisabledReason }}</span>
        <UButton color="neutral" variant="outline" @click="backfillVisible = false">{{ t('production.process_time_limit_panel.text_2cd0f3be8738') }}</UButton>
        <UButton
          color="primary"
          :disabled="!!backfillDisabledReason"
          data-testid="time-limit-backfill-submit"
          @click="submitBackfill"
        >{{ t('production.process_time_limit_panel.text_3cf1e4dc9adc') }}</UButton>
      </template>
    </CompatDialog>
    <CompatDialog
      v-model="forceVisible"
      :title="t('production.process_time_limit_panel.force_release_title_363f6f33f379', { value1: forceRow?.batchNumber ?? t('production.process_time_limit_panel.fallback_batch_5a4dd048e270') })"
      width="440px"
      append-to-body
      data-testid="time-limit-force-release-dialog"
    >
      <p class="time-limit-backfill-tip">
        {{ t('production.process_time_limit_panel.force_release_tip_714c94c3bf83') }}
      </p>
      <CompatForm label-position="top">
        <CompatFormItem :label="t('production.process_time_limit_panel.force_release_reason_label_3ef287f92e87')" required>
          <UTextarea
            v-model="forceReason"
            :rows="3"
            :maxlength="2000"
            :placeholder="t('production.process_time_limit_panel.force_release_reason_placeholder_6dfef2a9ffbd')"
            class="w-full"
            data-testid="time-limit-force-release-reason"
          />
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <span v-if="forceDisabledReason" class="time-limit-backfill-tip">{{ forceDisabledReason }}</span>
        <UButton color="neutral" variant="outline" @click="forceVisible = false">{{ t('production.process_time_limit_panel.text_2cd0f3be8738') }}</UButton>
        <UButton
          color="warning"
          :disabled="!!forceDisabledReason"
          data-testid="time-limit-force-release-submit"
          @click="submitForceRelease"
        >{{ t('production.process_time_limit_panel.force_release_submit_09d54c4c032c') }}</UButton>
      </template>
    </CompatDialog>
  </section>
</template>

<style scoped>
.time-limit-backfill-tip {
  color: var(--el-text-color-secondary);
  font-size: 13px;
  margin-right: 8px;
}
.time-limit-panel {
  margin-bottom: 8px;
  border: 1px solid var(--el-border-color-lighter, var(--cs-border));
  border-radius: 6px;
  padding: 8px 12px;
  background: var(--el-fill-color-blank, #fff);
  font-size: 13px;
}
.time-limit-title { display: flex; gap: 8px; align-items: baseline; margin-bottom: 4px; }
.time-limit-sub { color: var(--el-text-color-secondary, var(--cs-muted)); font-size: 12px; }
.time-limit-failed { margin: 0; color: var(--el-color-danger, var(--cs-danger)); }
.time-limit-owner-notice { margin: 0; color: var(--el-color-warning, var(--cs-warning)); }
.time-limit-table { width: 100%; border-collapse: collapse; }
.time-limit-table th, .time-limit-table td {
  padding: 3px 12px 3px 0; text-align: left; vertical-align: top; font-variant-numeric: tabular-nums;
}
.time-limit-table th { color: var(--el-text-color-secondary, var(--cs-muted)); font-weight: normal; }
.time-limit-actions { white-space: nowrap; }
</style>
