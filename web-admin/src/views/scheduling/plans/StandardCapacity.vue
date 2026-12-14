<script setup lang="ts">
import { ref, watch } from 'vue';
import { i18n } from '@/i18n';
import { getErrorMessage } from '@/utils/errorToast';
import { formatQty } from './formatQty';
import { previewStandardCapacity, type StandardCapacityPreview } from '@/api/scheduling';

const props = defineProps<{ factoryId: string; firstDay: string; lineId: string; planIds: string[] }>();
const t = i18n.global.t;
const days = ref(1);
const result = ref<StandardCapacityPreview>();
const loading = ref(false);
const errorMessage = ref('');
let revision = 0;
watch(() => [props.factoryId, props.firstDay, props.lineId, days.value, ...props.planIds], () => {
  revision++;
  loading.value = false;
  errorMessage.value = '';
  result.value = undefined;
}, { flush: 'sync' });

async function preview() {
  const current = ++revision;
  loading.value = true;
  errorMessage.value = '';
  result.value = undefined;
  try {
    const response = await previewStandardCapacity(props.factoryId, {
      firstDay: props.firstDay, days: days.value, productionLineId: props.lineId, planIds: [...props.planIds],
    });
    if (current !== revision) return;
    if (!response.success || !response.data) errorMessage.value = response.message?.trim() || t('common.capacityB.error');
    else result.value = response.data;
  } catch (error) {
    if (current === revision) errorMessage.value = getErrorMessage(error, '').trim() || t('common.capacityB.error');
  } finally {
    if (current === revision) loading.value = false;
  }
}

function amount(value: number | null | undefined, unit: string) {
  const formatted = formatQty(value);
  return formatted === '—' ? formatted : `${formatted} ${unit}`;
}
</script>

<template>
  <section class="standard" data-testid="standard-capacity">
    <div class="toolbar">
      <strong>{{ t('common.capacityB.title') }}</strong>
      <label>{{ t('common.capacityB.period') }}
        <select v-model.number="days">
          <option v-for="n in [1, 7, 14, 30]" :key="n" :value="n">{{ n }}</option>
        </select>
      </label>
      <el-button type="primary" plain :loading="loading" :disabled="loading" data-testid="capacity-preview" @click="preview">
        {{ t('common.capacityB.preview') }}
      </el-button>
    </div>
    <p>{{ t('common.capacityB.note') }}</p>
    <p v-if="errorMessage" role="alert">{{ errorMessage }}</p>
    <div v-if="result" aria-live="polite">
      <div class="toolbar">
        <strong>{{ result.lineName }} · {{ result.firstDay }}</strong>
        <span>{{ t('common.capacityB.occupied', { used: result.occupiedDays, days: result.days }) }}</span>
        <strong :class="{ overload: (result.loadRate ?? 0) > 1 }">
          {{ t('common.capacityB.load') }}
          {{ result.loadRate == null ? '—' : Number((result.loadRate * 100).toFixed(2)) + '%' }}
        </strong>
      </div>
      <p v-if="result.loadRate == null">{{ t('common.capacityB.incomplete') }}</p>
      <div class="scroll">
        <table>
          <thead><tr>
            <th>{{ t('common.capacityB.plan') }}</th>
            <th>{{ t('common.capacityB.standard') }}</th>
            <th>{{ t('common.capacityB.theory') }}</th>
            <th>{{ t('common.capacityB.remaining') }}</th>
            <th>{{ t('common.capacityB.suggested') }}
              <small class="estimate">{{ t('common.capacityB.crossLine') }}</small>
            </th>
            <th>{{ t('common.capacityB.history') }}</th>
          </tr></thead>
          <tbody>
            <template v-for="item in result.items" :key="item.planId">
              <tr>
                <td>{{ item.productName }} · {{ item.planNumber }}</td>
                <td>{{ amount(item.standardPerDay, item.unit) }}</td>
                <td>{{ amount(item.theoretical, item.unit) }}</td>
                <td>{{ amount(item.remaining, item.unit) }}</td>
                <td><strong :title="item.suggested == null ? t('common.capacityB.' + item.status) : undefined">
                  {{ amount(item.suggested, item.unit) }}
                </strong></td>
                <td>{{ amount(item.historyPerDay, item.unit) }}
                  <small v-if="item.rawInputHistory">{{ t('common.capacityB.raw') }}</small>
                </td>
              </tr>
              <tr v-if="item.status !== 'SCHEDULED'">
                <td colspan="6" class="warning">
                  {{ t('common.capacityB.' + item.status) }}
                  <span v-if="item.status === 'UNIT_MISMATCH'"> ({{ item.standardUnit || '—' }} / {{ item.unit || '—' }})</span>
                </td>
              </tr>
            </template>
          </tbody>
        </table>
      </div>
      <p>{{ t('common.capacityB.basis') }}</p>
    </div>
  </section>
</template>

<style scoped>
.standard { margin-top: 16px; padding-top: 16px; border-top: 1px solid var(--el-border-color); }
.toolbar { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; }
select { margin-inline-start: 6px; padding: 5px; border: 1px solid var(--el-border-color); border-radius: 4px; }
p { font-size: 13px; color: var(--el-text-color-regular); line-height: 1.6; }
.scroll { overflow-x: auto; margin-top: 12px; }
.estimate { display: block; max-width: 22em; font-weight: normal; color: var(--el-text-color-regular); }
table { width: 100%; border-collapse: collapse; font-size: 14px; }
th, td { text-align: start; padding: 9px; border-bottom: 1px solid var(--el-border-color-lighter); }
th { background: var(--el-fill-color-light); }
.warning, .overload, [role="alert"] { color: var(--el-color-danger-dark-2); }
</style>
