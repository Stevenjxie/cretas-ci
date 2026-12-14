<script setup lang="ts">
import { ref, watch } from 'vue';
import { i18n } from '@/i18n';
import { previewStandardCapacity, type StandardCapacityPreview } from '@/api/scheduling';

const props = defineProps<{ factoryId: string; firstDay: string; lineId: string; planIds: string[] }>();
const t = i18n.global.t;
const days = ref(1);
const result = ref<StandardCapacityPreview>();
const loading = ref(false);
const failed = ref(false);
let revision = 0;
watch(() => [props.factoryId, props.firstDay, props.lineId, days.value, ...props.planIds], () => {
  revision++;
  loading.value = failed.value = false;
  result.value = undefined;
}, { flush: 'sync' });

async function preview() {
  const current = ++revision;
  loading.value = true;
  failed.value = false;
  result.value = undefined;
  try {
    const response = await previewStandardCapacity(props.factoryId, {
      firstDay: props.firstDay, days: days.value, productionLineId: props.lineId, planIds: [...props.planIds],
    });
    if (current !== revision) return;
    if (!response.success || !response.data) failed.value = true;
    else result.value = response.data;
  } catch {
    if (current === revision) failed.value = true;
  } finally {
    if (current === revision) loading.value = false;
  }
}

function amount(value: number | null | undefined, unit: string) {
  return value == null ? '—' : `${value} ${unit}`;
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
    <p v-if="failed" role="alert">{{ t('common.capacityB.error') }}</p>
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
            <th>{{ t('common.capacityB.suggested') }}</th>
            <th>{{ t('common.capacityB.history') }}</th>
          </tr></thead>
          <tbody>
            <template v-for="item in result.items" :key="item.planId">
              <tr>
                <td>{{ item.productName }} · {{ item.planNumber }}</td>
                <td>{{ amount(item.standardPerDay, item.unit) }}</td>
                <td>{{ amount(item.theoretical, item.unit) }}</td>
                <td>{{ amount(item.remaining, item.unit) }}</td>
                <td><strong>{{ amount(item.suggested, item.unit) }}</strong></td>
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
table { width: 100%; border-collapse: collapse; font-size: 14px; }
th, td { text-align: start; padding: 9px; border-bottom: 1px solid var(--el-border-color-lighter); }
th { background: var(--el-fill-color-light); }
.warning, .overload, [role="alert"] { color: var(--el-color-danger-dark-2); }
</style>
