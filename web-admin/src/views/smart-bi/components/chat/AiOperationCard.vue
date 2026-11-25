<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
/**
 * AI 操作确认卡 (2026-07-23 AI 读写分离 P2)
 *
 * 渲染 操作 tab 的写操作状态响应 (per 防呆五规则):
 * - WRITE_CONFIRM_REQUIRED → 「{intentName}」需要确认 + 「正在生成操作预览…」过渡态
 *   (父组件 AIQuery 收到此状态后自动 previewOnly 重发, 拿到 PREVIEW 后替换 response prop)
 * - PREVIEW + confirmableAction → 操作预览卡: previewData 键值网格 + [确认执行]/[取消]
 *   + expiresInSeconds 倒计时 (到 0 禁用按钮提示重新发起) — confirmToken TCC
 * - PREVIEW 无 confirmableAction → 「该操作暂不支持一键确认」info 卡
 * - NO_PERMISSION / PERMISSION_DENIED → 「需要 {中文名} 权限」卡
 * - DEMO_WRITE_BLOCKED → 演示环境 info 卡
 * - PENDING_APPROVAL → 已提交审批卡
 */
import { ref, computed, watch, onBeforeUnmount } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Loading, WarningFilled, InfoFilled, Lock, Clock, CircleCheckFilled } from '@element-plus/icons-vue';
import { confirmIntentAction, getPurchaseTaskGrantStatus, type IntentExecuteResponse, type PurchaseTaskOutcome } from '@/api/smartbi/intent-chat';
import { revokeControlledPurchase } from '@/api/controlledPurchase';
import { permissionDisplayName } from './permissionNames';
import { previewRows, isDiffPreview, type PreviewRow } from './aiWriteConfirmRows';

const { t: localize, zh } = useT();

const props = defineProps<{
  response: IntentExecuteResponse;
  factoryId: string;
  cancelHandler?: (grantId: string) => Promise<boolean>;
}>();

const emit = defineEmits<{
  (e: 'confirmed', result: IntentExecuteResponse): void;
  (e: 'cancelled'): void;
  (e: 'uncertain'): void;
  (e: 'recovered', outcome: PurchaseTaskOutcome): void;
}>();

const status = computed(() => String(props.response.status || '').toUpperCase());
/**
 * 意图的中文名。⛔ 没有名字时不回退到 intentCode (内部编码 `MATERIAL_INBOUND` 不给业务用户看, 标准 V3),
 * 显示「这项操作」。
 */
const genericIntentName = () => localize('common.aioperationcard.text_5d03aade572a');
const intentName = computed(() => props.response.intentName || genericIntentName());
/** 句子里用的「意图名」: 有名字加书名号, 没有名字就是「这项操作」(不出现「「这项操作」」) */
const intentLabel = computed(() => (
  !props.response.intentName || props.response.intentName === zh('common.aioperationcard.text_5d03aade572a')
    ? intentName.value : `「${intentName.value}」`
));
const confirmable = computed(() => props.response.confirmableAction ?? null);

// ── 预览行: 与 RN aiWriteConfirm.previewRows 同一套规则 (H3 / V3) ───────────
// 有 label 的键 + 中文键显示, 无 label 的英文键不显示; 对象值按「键：值」逐项, 不 JSON.stringify。
const rows = computed<PreviewRow[]>(() => {
  const action = confirmable.value;
  if (!action?.previewData) return previewRows(action);
  return previewRows({
    ...action,
    previewData: Object.fromEntries(Object.entries(action.previewData).filter(([key]) => key !== 'grantId')),
  });
});
const isDiff = computed(() => isDiffPreview(confirmable.value));

// ── 写操作影响契约 (2026-07-24): 改前/改后对比 + 影响说明 + 双重确认 ──────
/** 影响说明: 后端 impactSummary 优先; 缺失时按 actionType 给确定性兜底文案。 */
const impactText = computed(() => {
  const backend = confirmable.value?.impactSummary;
  if (backend) return backend;
  const at = String(confirmable.value?.actionType || '').toUpperCase();
  if (at === 'DELETE') return localize('common.aioperationcard.text_94c9bad99384', { intent: intentLabel.value });
  if (at === 'UPDATE') return localize('common.aioperationcard.text_3e80eefecdf7');
  return localize('common.aioperationcard.text_5b8fc25e6422');
});

/** 高危操作 (删除/HIGH/CRITICAL) 用更强确认措辞。 */
const isDestructive = computed(() => {
  const at = String(confirmable.value?.actionType || '').toUpperCase();
  const rl = String(confirmable.value?.riskLevel || '').toUpperCase();
  return at === 'DELETE' || rl === 'HIGH' || rl === 'CRITICAL';
});

// ── 确认/取消 状态机 ────────────────────────────────────────────────────
type Phase = 'idle' | 'pending' | 'done' | 'unknown' | 'cancelled';
const phase = ref<Phase>('idle');
const resultMessage = ref('');
const resultStatus = ref('');
const resultGrantId = ref('');
const checkingStatus = ref(false);
const recovery = ref<PurchaseTaskOutcome | null>(null);
const recoveryError = ref('');
const referenceError = ref('');
const confirmationError = ref('');
let responseGeneration = 0;

function responseReference(response: IntentExecuteResponse): { id: string; inconsistent: boolean } {
  const result = response.resultData?.grantId;
  const preview = response.confirmableAction?.previewData?.grantId;
  const invalid = (value: unknown) => value != null && (typeof value !== 'string' || !value.trim());
  if (invalid(result) || invalid(preview) || (result && preview && result !== preview)) {
    return { id: '', inconsistent: true };
  }
  return { id: typeof result === 'string' ? result : typeof preview === 'string' ? preview : '', inconsistent: false };
}
const recoveryGrantId = computed(() => resultGrantId.value || responseReference(props.response).id);
const isUnknown = computed(() => phase.value === 'unknown' || status.value === 'OUTCOME_UNKNOWN');
const isCanonicalPurchase = computed(() => props.response.intentCode === 'PURCHASE_ORDER_CREATE' || Boolean(recoveryGrantId.value));
watch(isUnknown, (unknown) => { if (unknown && isCanonicalPurchase.value) emit('uncertain'); });
const recoveryMessage = computed(() => {
  const state = recovery.value?.state.toUpperCase();
  if (!state) return localize('common.aioperationcard.text_1bf2b8ee435a');
  if (state === 'DRAFT' && recovery.value?.purchaseOrderId) {
    return localize('common.aioperationcard.text_2fa3d2221978');
  }
  if (state === 'REVOKED') return localize('common.aioperationcard.text_fbcc126e9976');
  if (state === 'EXPIRED') return localize('common.aioperationcard.text_f9953834f6e9');
  if (state === 'FAILED') return localize('common.aioperationcard.text_a114bc7191b7');
  if (state === 'PENDING') return localize('common.aioperationcard.text_e8256c87091a');
  return localize('common.aioperationcard.text_0d37e5e3301e');
});

async function handleCheckStatus() {
  if (checkingStatus.value || !recoveryGrantId.value) return;
  const factoryId = props.factoryId;
  const grantId = recoveryGrantId.value;
  const generation = responseGeneration;
  checkingStatus.value = true;
  recoveryError.value = '';
  try {
    const outcome = await getPurchaseTaskGrantStatus(factoryId, grantId);
    if (generation !== responseGeneration || factoryId !== props.factoryId || grantId !== recoveryGrantId.value) return;
    if (outcome.grantId !== grantId) throw new Error('处理参考不一致');
    recovery.value = outcome;
    if (isCanonicalPurchase.value) emit('recovered', outcome);
  } catch {
    if (generation === responseGeneration) {
      recoveryError.value = localize('common.aioperationcard.text_9ec6444fb30a');
    }
  } finally {
    if (generation === responseGeneration) checkingStatus.value = false;
  }
}

// ── 过期倒计时 (Rule 1: 预先显示边界) ───────────────────────────────────
const remainingSeconds = ref<number | null>(null);
let countdownTimer: ReturnType<typeof setInterval> | null = null;

function stopCountdown() {
  if (countdownTimer) {
    clearInterval(countdownTimer);
    countdownTimer = null;
  }
}

function startCountdown() {
  stopCountdown();
  const seconds = confirmable.value?.expiresInSeconds;
  if (typeof seconds !== 'number' || seconds <= 0) {
    remainingSeconds.value = typeof seconds === 'number' ? 0 : null;
    if (seconds === 0 && isCanonicalPurchase.value && phase.value === 'idle') phase.value = 'unknown';
    return;
  }
  remainingSeconds.value = Math.floor(seconds);
  countdownTimer = setInterval(() => {
    if (remainingSeconds.value !== null && remainingSeconds.value > 0) {
      remainingSeconds.value -= 1;
    }
    if (remainingSeconds.value !== null && remainingSeconds.value <= 0) {
      stopCountdown();
      if (isCanonicalPurchase.value && phase.value === 'idle') phase.value = 'unknown';
    }
  }, 1000);
}

const isExpired = computed(() => remainingSeconds.value !== null && remainingSeconds.value <= 0);

watch(
  () => [props.response, props.factoryId],
  () => {
    responseGeneration += 1;
    // 父组件把 WRITE_CONFIRM_REQUIRED 换成 PREVIEW 响应时重置本卡状态。
    phase.value = 'idle';
    resultMessage.value = '';
    resultStatus.value = '';
    resultGrantId.value = '';
    checkingStatus.value = false;
    recovery.value = null;
    recoveryError.value = '';
    referenceError.value = '';
    confirmationError.value = '';
    if (status.value === 'PREVIEW' && confirmable.value) startCountdown();
    else stopCountdown();
  },
  { immediate: true },
);

onBeforeUnmount(() => { responseGeneration += 1; stopCountdown(); });

async function handleConfirm() {
  const action = confirmable.value;
  if (!action || phase.value !== 'idle' || isExpired.value || confirmationError.value) return;
  const previewReference = responseReference(props.response);
  if (previewReference.inconsistent || (props.response.intentCode === 'PURCHASE_ORDER_CREATE' && !previewReference.id)) {
    confirmationError.value = localize('common.aioperationcard.text_ffd454110372');
    return;
  }
  const frozenGrantId = previewReference.id;
  const generation = responseGeneration;
  const factoryId = props.factoryId;
  phase.value = 'pending';
  // 双重确认 (2026-07-24 写操作契约): 预览卡按钮是第一道, 这里弹含影响
  // 摘要的二次确认是第二道 — 用户在看过对比和影响后再点一次才执行。
  try {
    await ElMessageBox.confirm(
      impactText.value,
      isDestructive.value ? localize('common.aioperationcard.text_479f9ae2bae2', { intent: intentName.value }) : localize('common.aioperationcard.text_79bbec84366d', { intent: intentName.value }),
      {
        confirmButtonText: isDestructive.value ? localize('common.aioperationcard.text_1b7a1032914a') : localize('common.aioperationcard.text_68a35e224268'),
        cancelButtonText: localize('common.action.cancel'),
        type: isDestructive.value ? 'error' : 'warning',
      },
    );
  } catch {
    if (generation === responseGeneration) phase.value = 'idle';
    return; // 用户在二次确认处取消 — 卡片保持可再次确认
  }
  if (generation !== responseGeneration || factoryId !== props.factoryId) return;
  try {
    const result = await confirmIntentAction(factoryId, action.confirmToken, {
      commandDigest: action.commandDigest,
      expiresAt: action.expiresAt,
    });
    if (generation !== responseGeneration || factoryId !== props.factoryId) return;
    stopCountdown();
    const returnedReference = responseReference(result);
    if (returnedReference.inconsistent || (frozenGrantId && returnedReference.id !== frozenGrantId)) {
      resultGrantId.value = frozenGrantId;
      referenceError.value = localize('common.aioperationcard.text_db2373b03045');
      resultStatus.value = 'OUTCOME_UNKNOWN';
      phase.value = 'unknown';
      return;
    }
    resultStatus.value = String(result.status || '').toUpperCase();
    resultGrantId.value = frozenGrantId || returnedReference.id;
    phase.value = resultStatus.value === 'OUTCOME_UNKNOWN'
      || (isCanonicalPurchase.value && resultStatus.value !== 'SUCCESS') ? 'unknown' : 'done';
    resultMessage.value = result.message || result.formattedText
      || (resultStatus.value === 'SUCCESS' ? localize('common.aioperationcard.text_a506d47b3b8f') : localize('common.aioperationcard.text_156ca5914574'));
    emit('confirmed', result);
  } catch (e) {
    if (generation !== responseGeneration || factoryId !== props.factoryId) return;
    if (e instanceof Error && 'confirmationNotSent' in e && e.confirmationNotSent === true) {
      confirmationError.value = e.message;
      phase.value = 'idle';
      return;
    }
    if (recoveryGrantId.value || props.response.intentCode === 'PURCHASE_ORDER_CREATE') {
      stopCountdown();
      phase.value = 'unknown';
      return;
    }
    phase.value = 'idle';
    const msg = e instanceof Error ? e.message : String(e);
    ElMessage({ message: localize('common.aioperationcard.text_aa683d0f0cea', { detail: msg }), type: 'error', duration: 0, showClose: true });
  }
}

async function handleCancel() {
  if (phase.value !== 'idle') return;
  if (isCanonicalPurchase.value) {
    const grantId = recoveryGrantId.value;
    if (!grantId || responseReference(props.response).inconsistent) {
      phase.value = 'unknown';
      return;
    }
    const generation = responseGeneration;
    const factoryId = props.factoryId;
    phase.value = 'pending';
    let acknowledged = false;
    try {
      if (props.cancelHandler) acknowledged = await props.cancelHandler(grantId);
      else {
        const result = await revokeControlledPurchase(factoryId, grantId, null, '用户取消采购预览');
        acknowledged = result.grantId === grantId && result.state === 'REVOKED';
      }
    } catch { acknowledged = false; }
    if (generation !== responseGeneration || factoryId !== props.factoryId) return;
    if (!acknowledged) { phase.value = 'unknown'; return; }
  }
  stopCountdown();
  phase.value = 'cancelled';
  emit('cancelled');
}

const permissionLabel = computed(() => permissionDisplayName(props.response.requiredPermission));
</script>

<template>
  <!-- 已取消 → 收起成一行 -->
  <div v-if="phase === 'cancelled'" class="op-card-cancelled">{{ localize('common.aioperationcard.text_a37778f17c5f') }}</div>

  <div v-else-if="isUnknown" class="op-card op-card--confirm" data-testid="purchase-outcome-recovery" aria-live="polite">
    <div class="op-card-header">
      <el-icon><WarningFilled /></el-icon>
      <span v-if="isCanonicalPurchase">{{ recovery?.state === 'DRAFT' && recovery.purchaseOrderId ? localize('common.aioperationcard.text_50cd4ad2d5a8') : localize('common.aioperationcard.text_72a8bca10ef1') }}</span>
      <span v-else data-testid="aiop-outcome-unknown">{{ localize('common.aioperationcard.text_90c5916ac168', { intent: intentLabel }) }}</span>
    </div>
    <div v-if="isCanonicalPurchase" class="op-card-body">
      <p>{{ recoveryMessage }}</p>
      <p v-if="referenceError" role="alert">{{ referenceError }}</p>
      <p v-if="recoveryError" role="alert">{{ recoveryError }}</p>
      <p v-if="!recoveryGrantId">{{ localize('common.aioperationcard.text_1609d5533bc8') }}</p>
    </div>
    <!-- 非采购写操作结果不明 (可能已写入): 只让人去核对, ⛔ 不给重试 (会写两遍) -->
    <div v-else class="op-card-body">
      <p>{{ resultMessage || localize('common.aioperationcard.text_f3d6e52a27b8') }}</p>
    </div>
    <div v-if="recoveryGrantId" class="op-card-footer">
      <el-button :loading="checkingStatus" :disabled="checkingStatus" @click="handleCheckStatus">{{ localize('common.aioperationcard.text_1a3f708cc0d5') }}</el-button>
    </div>
  </div>

  <!-- WRITE_CONFIRM_REQUIRED: 过渡态, 父组件正在自动生成预览 -->
  <div v-else-if="status === 'WRITE_CONFIRM_REQUIRED'" class="op-card op-card--confirm">
    <div class="op-card-header">
      <el-icon><WarningFilled /></el-icon>
      <span>{{ localize('common.aioperationcard.text_6c4a57140dec', { intent: intentLabel }) }}</span>
    </div>
    <div class="op-card-body op-card-transient">
      <el-icon class="is-loading"><Loading /></el-icon>
      <span>{{ localize('common.aioperationcard.text_aee43bd5ce31') }}</span>
    </div>
  </div>

  <!-- PREVIEW + confirmableAction: 操作预览确认卡 -->
  <div v-else-if="status === 'PREVIEW' && confirmable" class="op-card op-card--preview">
    <div class="op-card-header">
      <el-icon><WarningFilled /></el-icon>
      <span>{{ localize('common.aioperationcard.text_1ffe79f1cd08', { intent: intentName }) }}</span>
    </div>
    <!-- 确认成功后卡体替换为结果 -->
    <div v-if="phase === 'done'" class="op-card-body">
      <div class="op-card-result">
        <!-- ALREADY_EXECUTED: 同一张确认凭据之前已经执行成功, 这次没有重复执行 —— 是成功, 不是失败 -->
        <el-icon v-if="resultStatus === 'SUCCESS' || resultStatus === 'ALREADY_EXECUTED'" class="op-result-icon-success"><CircleCheckFilled /></el-icon>
        <el-icon v-else><InfoFilled /></el-icon>
        <span class="op-result-message">{{ resultMessage }}</span>
        <el-tag v-if="resultStatus === 'DEMO_WRITE_BLOCKED'" type="info" size="small" effect="plain">{{ localize('common.aioperationcard.text_591a20411e75') }}</el-tag>
      </div>
    </div>
    <template v-else>
      <div class="op-card-body">
        <p v-if="confirmationError" role="alert">{{ confirmationError }}</p>
        <div v-if="confirmable.description" class="op-card-description">{{ confirmable.description }}</div>
        <!-- 影响说明 (写操作契约: 修改后的影响解释) -->
        <el-alert
          :title="impactText"
          :type="isDestructive ? 'error' : 'warning'"
          :closable="false"
          class="op-impact-alert"
        />
        <!-- 改前/改后对比表 (写操作契约: 对比) -->
        <div v-if="isDiff && rows.length" class="op-diff-table" data-testid="aiop-rows">
          <div class="op-diff-head">{{ localize('common.aioperationcard.text_49ecd0e342d6') }}</div>
          <div class="op-diff-head">{{ localize('common.aioperationcard.text_cb62ebd689ee') }}</div>
          <div class="op-diff-head">{{ localize('common.aioperationcard.text_8d6d51f14a6e') }}</div>
          <template v-for="row in rows" :key="row.key">
            <div class="op-diff-key">{{ row.label }}</div>
            <div class="op-diff-cur">{{ row.before }}</div>
            <div class="op-diff-next" :class="{ 'op-diff-changed': row.changed }">{{ row.value }}</div>
          </template>
        </div>
        <div v-else-if="!isDiff && rows.length" class="op-preview-grid" data-testid="aiop-rows">
          <template v-for="row in rows" :key="row.key">
            <div class="op-preview-key">{{ row.label }}</div>
            <div class="op-preview-value">{{ row.value }}</div>
          </template>
        </div>
        <pre v-else class="op-preview-raw">{{ response.message }}</pre>
      </div>
      <div class="op-card-footer">
        <span v-if="isExpired" class="op-expired-hint">{{ localize('common.aioperationcard.text_4765dea36caf') }}</span>
        <span v-else-if="remainingSeconds !== null" class="op-countdown">
          <el-icon><Clock /></el-icon> {{ localize('common.aioperationcard.text_d15fbf69c5f0', { seconds: remainingSeconds }) }}
        </span>
        <el-button
          type="primary"
          size="default"
          :loading="phase === 'pending'"
          :disabled="phase === 'pending' || isExpired || !!confirmationError"
          @click="handleConfirm"
        >{{ localize('common.aioperationcard.text_68a35e224268') }}</el-button>
        <el-button size="default" :disabled="phase === 'pending'" @click="handleCancel">{{ localize('common.aioperationcard.text_2cd0f3be8738') }}</el-button>
      </div>
    </template>
  </div>

  <!-- PREVIEW 无 confirmableAction: 不支持一键确认 (Rule 5: 给出路) -->
  <div v-else-if="status === 'PREVIEW'" class="op-card op-card--info">
    <div class="op-card-header">
      <el-icon><InfoFilled /></el-icon>
      <span>{{ intentName }}</span>
    </div>
    <div class="op-card-body">{{ localize('common.aioperationcard.text_965a1944a1b4') }}</div>
  </div>

  <!-- NO_PERMISSION / PERMISSION_DENIED -->
  <div v-else-if="status === 'NO_PERMISSION' || status === 'PERMISSION_DENIED'" class="op-card op-card--denied">
    <div class="op-card-header">
      <el-icon><Lock /></el-icon>
      <span>{{ localize('common.aioperationcard.text_5e3c8a262b61') }}</span>
    </div>
    <div class="op-card-body">
      <template v-if="response.requiredPermission">
        {{ localize('common.aioperationcard.text_7736f46eb453', { permission: permissionLabel }) }}
      </template>
      <template v-else>{{ response.message || localize('common.aioperationcard.text_9193612bb0b9') }}</template>
    </div>
  </div>

  <!-- DEMO_WRITE_BLOCKED -->
  <div v-else-if="status === 'DEMO_WRITE_BLOCKED'" class="op-card op-card--info">
    <div class="op-card-header">
      <el-icon><InfoFilled /></el-icon>
      <span>{{ intentName }}</span>
      <el-tag type="info" size="small" effect="plain">{{ localize('common.aioperationcard.text_591a20411e75') }}</el-tag>
    </div>
    <div class="op-card-body">{{ response.message || localize('common.aioperationcard.text_d9585141e95c') }}</div>
  </div>

  <!-- PENDING_APPROVAL -->
  <div v-else-if="status === 'PENDING_APPROVAL'" class="op-card op-card--info">
    <div class="op-card-header">
      <el-icon><Clock /></el-icon>
      <span>{{ localize('common.aioperationcard.text_ff5df69ea554') }}</span>
    </div>
    <div class="op-card-body">{{ response.message || localize('common.aioperationcard.text_46f8c1ba2e20') }}</div>
  </div>

  <!-- 兜底: 未知操作状态按纯文本渲染 -->
  <div v-else class="op-card op-card--info">
    <div class="op-card-body">{{ response.message || response.formattedText }}</div>
  </div>
</template>

<style lang="scss" scoped>
.op-card {
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
  background: var(--el-bg-color);
  overflow: hidden;
  max-width: 560px;
}

.op-card--confirm,
.op-card--preview {
  border-color: var(--el-color-warning-light-5);

  .op-card-header {
    background: var(--el-color-warning-light-9);
    color: var(--el-color-warning-dark-2);
  }
}

.op-card--denied {
  border-color: var(--el-color-danger-light-5);

  .op-card-header {
    background: var(--el-color-danger-light-9);
    color: var(--el-color-danger-dark-2);
  }
}

.op-card--info {
  border-color: var(--el-border-color);

  .op-card-header {
    background: var(--el-fill-color-light);
    color: var(--el-text-color-primary);
  }
}

.op-card-header {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 12px;
  font-weight: 600;
  font-size: 14px;
}

.op-card-body {
  padding: 12px;
  font-size: 13px;
  color: var(--el-text-color-primary);
}

.op-card-transient {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--el-text-color-secondary);
}

.op-card-description {
  margin-bottom: 8px;
  color: var(--el-text-color-secondary);
}

.op-preview-grid {
  display: grid;
  grid-template-columns: minmax(90px, auto) 1fr;
  gap: 4px 12px;
}

.op-preview-key {
  color: var(--el-text-color-secondary);
  word-break: break-all;
}

.op-preview-value {
  color: var(--el-text-color-primary);
  word-break: break-all;
}

.op-preview-raw {
  margin: 0;
  padding: 8px;
  background: var(--el-fill-color-light);
  border-radius: 4px;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 240px;
  overflow: auto;
}

.op-card-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding: 8px 12px;
  border-top: 1px solid var(--el-border-color-lighter);
}

.op-countdown {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-right: auto;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.op-expired-hint {
  margin-right: auto;
  font-size: 12px;
  color: var(--el-color-danger);
}

.op-card-result {
  display: flex;
  align-items: center;
  gap: 8px;
}

.op-result-icon-success {
  color: var(--el-color-success);
}

.op-result-message {
  flex: 1;
  white-space: pre-wrap;
}

.op-card-cancelled {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

/* ── 写操作影响契约 (2026-07-24) ── */
.op-impact-alert {
  margin-bottom: 10px;
}
.op-diff-table {
  display: grid;
  grid-template-columns: minmax(80px, auto) 1fr 1fr;
  gap: 4px 12px;
  font-size: 13px;
  margin-bottom: 8px;
}
.op-diff-head {
  font-weight: 600;
  color: var(--el-text-color-secondary);
  border-bottom: 1px solid var(--el-border-color-lighter);
  padding-bottom: 4px;
}
.op-diff-key {
  color: var(--el-text-color-secondary);
}
.op-diff-cur {
  color: var(--el-text-color-regular);
}
.op-diff-next {
  color: var(--el-text-color-regular);
}
.op-diff-changed {
  color: var(--el-color-danger);
  font-weight: 600;
}
</style>
