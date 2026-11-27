<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { useT } from '@/i18n-pilot/useT';
import { readImportReconSummary, saveImportReconTolerance, type ImportReconSummary,
  type ImportReconTolerance } from '@/api/importRecon';

const props = defineProps<{ factoryId: string; refreshKey: number }>();
const { t } = useT();
const summary = ref<ImportReconSummary>();
const busy = ref(false);
const failed = ref(false);
const saving = ref(false);
const mode = ref<ImportReconTolerance['mode']>('ABSOLUTE');
const amount = ref('');

const fieldError = computed(() => {
  if (!/^[0-9]{1,30}(\.[0-9]{1,30})?$/.test(amount.value)) return t('importRecon.tolerance.decimalError');
  if (mode.value === 'PERCENT') {
    const [whole, fraction = ''] = amount.value.split('.');
    if (Number(whole) > 100 || (Number(whole) === 100 && /[1-9]/.test(fraction))) {
      return t('importRecon.tolerance.percentError');
    }
  }
  return '';
});

function applyTolerance(tolerance: ImportReconTolerance) {
  mode.value = tolerance.mode;
  amount.value = tolerance.value;
}

async function saveTolerance() {
  const current = summary.value;
  if (!current?.canEditTolerance || fieldError.value || saving.value) return;
  saving.value = true;
  try {
    const response = await saveImportReconTolerance(props.factoryId, { mode: mode.value, value: amount.value });
    if (summary.value === current && response.success && response.data) {
      current.tolerance = response.data;
      applyTolerance(response.data);
      ElMessage.success(t('importRecon.tolerance.saved'));
    }
  } catch (error) {
    // The request interceptor displays the server's actionable error.
    if (!(error instanceof Error)) throw error;
  } finally {
    saving.value = false;
  }
}

watch(() => [props.factoryId, props.refreshKey] as const, async ([factoryId], _previous, onCleanup) => {
  let current = true;
  onCleanup(() => { current = false; });
  summary.value = undefined;
  failed.value = false;
  busy.value = true;
  try {
    const response = await readImportReconSummary(factoryId);
    if (!current) return;
    if (response.success && response.data) {
      summary.value = response.data;
      if (response.data.tolerance) applyTolerance(response.data.tolerance);
    } else failed.value = true;
  } catch {
    if (current) failed.value = true;
  } finally {
    if (current) busy.value = false;
  }
}, { immediate: true });
</script>

<template>
  <el-card shadow="never" data-testid="import-recon-panel">
    <p v-if="busy" role="status">{{ t('importRecon.loading') }}</p>
    <p v-else-if="failed" role="alert">{{ t('importRecon.readError') }}</p>
    <template v-else-if="summary">
      <section v-if="summary.tolerance" class="tolerance-settings">
        <p data-testid="import-recon-tolerance">
          {{ t(`importRecon.tolerance.current.${summary.tolerance.mode}`, { value: summary.tolerance.value }) }}
        </p>
        <el-form v-if="summary.canEditTolerance" label-position="top" @submit.prevent="saveTolerance">
          <el-form-item :label="t('importRecon.tolerance.mode')">
            <el-radio-group v-model="mode" :disabled="saving" :aria-label="t('importRecon.tolerance.mode')">
              <el-radio value="ABSOLUTE">{{ t('importRecon.tolerance.absolute') }}</el-radio>
              <el-radio value="PERCENT">{{ t('importRecon.tolerance.percent') }}</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item :label="t('importRecon.tolerance.value')" :error="fieldError" for="import-recon-tolerance-value">
            <el-input id="import-recon-tolerance-value" v-model="amount" inputmode="decimal" :disabled="saving">
              <template #append>{{ mode === 'ABSOLUTE' ? 'kg' : '%' }}</template>
            </el-input>
          </el-form-item>
          <p>{{ t('importRecon.tolerance.effect') }}</p>
          <el-button type="primary" native-type="submit" :loading="saving" :disabled="!!fieldError">
            {{ t('importRecon.tolerance.save') }}
          </el-button>
        </el-form>
      </section>
      <p data-testid="import-recon-status" role="status">{{ t(`importRecon.status.${summary.status}`) }}</p>
      <template v-if="summary.run && !['FAILED', 'PENDING'].includes(summary.status)">
        <p v-if="summary.run.checkedDays > 0">
          {{ t('importRecon.checked', { days: summary.run.checkedDays, differences: summary.run.differences }) }}
        </p>
        <p v-if="summary.run.omitted > 0" role="alert" data-testid="import-recon-truncated">
          {{ t('importRecon.truncated', { count: summary.run.omitted }) }}
        </p>
        <ul v-if="summary.run.unchecked.length">
          <li v-for="(item, index) in summary.run.unchecked.slice(0, 10)" :key="index">
            <span v-if="item.date">{{ item.date }} · </span>
            <span v-if="item.source">{{ t(`importRecon.source.${item.source}`) }} · </span>
            {{ t(`importRecon.reason.${item.reason}`) }}
          </li>
          <li v-if="summary.run.unchecked.length > 10">
            {{ t('importRecon.moreDays', { count: summary.run.unchecked.length - 10 }) }}
          </li>
        </ul>
      </template>
      <p v-if="summary.openCount > 0">{{ t('importRecon.open', { count: summary.openCount }) }}</p>
      <p v-if="summary.openCount > summary.differences.length">
        {{ t('importRecon.firstRows', { count: summary.differences.length }) }}
      </p>
      <article v-for="diff in summary.differences" :key="`${diff.date}/${diff.code}`" class="difference">
        <strong>{{ t('importRecon.difference', {
          date: diff.date, code: diff.code, quantity: diff.difference, unit: t(`importRecon.unit.${diff.unit}`),
        }) }}</strong>
        <div v-for="(side, index) in [diff.day, diff.lot]" :key="index">
          {{ side.file }}<template v-if="side.sheets.length"> · {{ side.sheets.join(', ') }}</template> ·
          {{ side.quantity === null ? t('importRecon.noRecord') : `${side.quantity} ${t(`importRecon.unit.${diff.unit}`)}` }}
          <span v-if="side.lots.length"> · {{ t('importRecon.lots', { lots: side.lots.join(', ') }) }}</span>
        </div>
      </article>
    </template>
  </el-card>
</template>

<style scoped>
.difference { padding: 12px 0; border-top: 1px solid var(--el-border-color-lighter); overflow-wrap: anywhere; }
.tolerance-settings { padding-bottom: 16px; border-bottom: 1px solid var(--el-border-color-lighter); }
.tolerance-settings .el-input { max-width: 280px; }
</style>
