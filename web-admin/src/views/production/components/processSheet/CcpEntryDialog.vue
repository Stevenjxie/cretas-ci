<script setup lang="ts">
import { CompatDialog, CompatForm, CompatFormItem, CompatInput, CompatInputNumber } from '@/components/compat';

import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
/**
 * 缺口 13: 正式报工前录入本工序的关键控制点 (CCP) 实测值。
 *
 * 防呆:
 *   - Rule 1 边界前置: 每项先显示「合格范围 + 单位」再让填; 填的过程中超出范围立刻红字提示后果
 *   - Rule 2 身份: 标题带工序名 + 批次/行
 *   - 全部填完才能确认 (按钮旁写明还差哪几项)
 *
 * 用法: `const readings = await dialogRef.value.collect(checkpoints, '卤煮 — 第 2 行')`;
 *       返回 null = 用户取消 (调用方不提交报工)。
 */
import { computed, ref } from 'vue';
import { formatLimit, isOutOfLimit, type CcpReading, type CcpStepCheckpoint } from '@/api/ccp';

const visible = ref(false);
const title = ref('');
const checkpoints = ref<CcpStepCheckpoint[]>([]);
const values = ref<Record<number, number | null>>({});
const notes = ref('');
let resolver: ((r: CcpReading[] | null) => void) | null = null;

const missing = computed(() => checkpoints.value.filter((c) => values.value[c.checkpointId] == null));
const outOfLimit = computed(() => checkpoints.value.filter((c) =>
  isOutOfLimit(values.value[c.checkpointId], c.criticalLimitMin, c.criticalLimitMax)));
const confirmDisabledReason = computed(() => (missing.value.length
  ? t('production.ccp_entry_dialog.text_c2e39775f582', { value1: String(missing.value.map((c) => c.name).join('、')) })
  : null));

function collect(cps: CcpStepCheckpoint[], dialogTitle: string): Promise<CcpReading[] | null> {
  checkpoints.value = cps;
  values.value = Object.fromEntries(cps.map((c): [number, number | null] => [c.checkpointId, null]));
  notes.value = '';
  title.value = dialogTitle;
  visible.value = true;
  return new Promise((resolve) => { resolver = resolve; });
}

function finish(result: CcpReading[] | null) {
  visible.value = false;
  const r = resolver;
  resolver = null;
  r?.(result);
}

function confirm() {
  if (confirmDisabledReason.value) return;
  finish(checkpoints.value.map((c) => ({
    checkpointId: c.checkpointId,
    measuredValue: Number(values.value[c.checkpointId]),
    notes: notes.value.trim() || null,
  })));
}

defineExpose({ collect });
</script>

<template>
  <CompatDialog
    v-model="visible"
    :title="t('production.ccp_entry_dialog.text_e8fac12754d2', { value1: String(title) })"
    width="560px"
    :close-on-click-modal="false"
    @close="resolver && finish(null)"
  >
    <p class="lead">{{ t('production.ccp_entry_dialog.text_dc8fbe3feae7') }}</p>
    <CompatForm label-position="top">
      <CompatFormItem v-for="cp in checkpoints" :key="cp.checkpointId" :label="`${cp.name}（${cp.checkpointCode}）`" required>
        <div class="limit">{{ t('production.ccp_entry_dialog.copy_023d7d33e38c') }}<b>{{ formatLimit(cp) }}</b></div>
        <div v-if="cp.monitoringProcedure" class="procedure">{{ t('production.ccp_entry_dialog.copy_d051e55b86bd', { method: cp.monitoringProcedure }) }}</div>
        <CompatInputNumber
          v-model="values[cp.checkpointId]"
          :precision="2"
          :controls="false"
          :placeholder="t('production.ccp_entry_dialog.text_00dd8d7084d1', { value1: String(cp.unit) })"
          style="width: 220px"
          :data-testid="`ccp-input-${cp.checkpointCode}`"
        />
        <span class="unit">{{ cp.unit }}</span>
        <div
          v-if="isOutOfLimit(values[cp.checkpointId], cp.criticalLimitMin, cp.criticalLimitMax)"
          class="out-of-limit"
          :data-testid="`ccp-out-${cp.checkpointCode}`"
        >
          {{ t('production.ccp_entry_dialog.text_6094ece7650d') }}
          <template v-if="cp.correctiveAction">{{ t('production.ccp_entry_dialog.copy_ad31dc4ed4fd', { action: cp.correctiveAction }) }}</template>
        </div>
      </CompatFormItem>
      <CompatFormItem :label="t('production.ccp_entry_dialog.label_b405227c7e3f')">
        <CompatInput v-model="notes" maxlength="200" show-word-limit :placeholder="t('production.ccp_entry_dialog.placeholder_9258818c7fe8')" />
      </CompatFormItem>
    </CompatForm>
    <template #footer>
      <span v-if="confirmDisabledReason" class="disabled-reason">{{ confirmDisabledReason }}</span>
      <span v-else-if="outOfLimit.length" class="warn">{{ t('production.ccp_entry_dialog.copy_016034d1a39d', { count: outOfLimit.length }) }}</span>
      <UButton color="neutral" variant="outline" @click="finish(null)">{{ t('production.ccp_entry_dialog.text_3160fc9159f0') }}</UButton>
      <UButton
        color="primary"
        :disabled="!!confirmDisabledReason"
        data-testid="ccp-confirm"
        @click="confirm"
      >
        {{ t('production.ccp_entry_dialog.text_9dc1a4707597') }}
      </UButton>
    </template>
  </CompatDialog>
</template>

<style scoped>
.lead {
  margin: 0 0 12px;
  color: var(--cs-muted);
  font-size: 13px;
}
.limit {
  font-size: 13px;
  color: var(--cs-text);
  width: 100%;
}
.procedure {
  font-size: 12px;
  color: var(--cs-muted);
  width: 100%;
  margin-bottom: 4px;
}
.unit {
  margin-left: 8px;
  color: var(--cs-muted);
}
.out-of-limit {
  width: 100%;
  margin-top: 4px;
  color: var(--cs-danger);
  font-size: 12px;
  line-height: 1.5;
}
.disabled-reason {
  color: var(--cs-danger);
  font-size: 12px;
  margin-right: 12px;
}
.warn {
  color: var(--cs-warning);
  font-size: 12px;
  margin-right: 12px;
}
</style>
