<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { effectiveLocale } from '@/i18n/preferences';
import { useT } from '@/i18n-pilot/useT';
import {
  exportLaborReview, getLaborReview, laborReviewStatuses,
  type LaborReviewExternalStatus, type LaborReviewFilter, type LaborReviewResult, type LaborReviewStatus,
} from '@/api/costLaborReview';

const props = defineProps<{ factoryId: string; dates: [string, string] }>();
const { t } = useT();
const tx = (key: string) => t(`production.costLaborReview.${key}`);
const statusLabel = (status: LaborReviewStatus | LaborReviewExternalStatus) => tx(status);
const dateRange = ref<[string, string] | null>([...props.dates]);
const process = ref('');
const productId = ref('');
const order = ref('');
const result = ref<LaborReviewResult>();
const busy = ref(false);
const exporting = ref(false);
const queryError = ref('');
const exportError = ref('');
const page = ref(1);
const pageSize = 30;
let query: AbortController | undefined;
let download: AbortController | undefined;
const rows = computed(() => result.value?.rows.slice((page.value - 1) * pageSize, page.value * pageSize) ?? []);
const canExport = computed(() => {
  const applied = result.value?.filter;
  return !!applied && applied.startDate === dateRange.value?.[0] && applied.endDate === dateRange.value?.[1]
    && applied.process === process.value.trim() && applied.productId === productId.value.trim()
    && applied.order === order.value.trim();
});
const number = (value: number | null | undefined) => value == null ? '—'
  : new Intl.NumberFormat(effectiveLocale.value, { maximumFractionDigits: 4 }).format(value);
const amount = (value: number | null | undefined) => {
  if (result.value?.amountsMasked) return tx('masked');
  return value == null ? '—' : new Intl.NumberFormat(effectiveLocale.value, {
    style: 'currency', currency: result.value?.currency ?? 'CNY', currencyDisplay: 'code',
  }).format(value);
};
const dataTime = computed(() => result.value && new Intl.DateTimeFormat(effectiveLocale.value, {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'UTC',
}).format(new Date(result.value.dataAsOf)));
const totals = computed(() => [
  { key: 'ruleAmount', value: result.value?.ruleTotal },
  { key: 'externalAmount', value: result.value?.externalTotal },
  { key: 'difference', value: result.value?.differenceTotal },
]);

async function load() {
  if (!props.factoryId || !dateRange.value) return;
  query?.abort();
  download?.abort();
  exporting.value = false;
  const current = new AbortController();
  query = current;
  const [startDate, endDate] = dateRange.value;
  const filter: LaborReviewFilter = { startDate, endDate, process: process.value, productId: productId.value, order: order.value };
  result.value = undefined;
  queryError.value = '';
  exportError.value = '';
  page.value = 1;
  busy.value = true;
  try {
    const response = await getLaborReview(props.factoryId, filter, current.signal);
    if (!response.success || !response.data) throw new Error(response.message || tx('loadError'));
    if (!current.signal.aborted) result.value = response.data;
  } catch (error) {
    if (!current.signal.aborted) queryError.value = error instanceof Error ? error.message : tx('loadError');
  } finally {
    if (!current.signal.aborted) busy.value = false;
  }
}

async function downloadReview() {
  if (!result.value || !canExport.value || exporting.value) return;
  const current = new AbortController();
  download = current;
  exporting.value = true;
  exportError.value = '';
  try {
    const file = await exportLaborReview(props.factoryId, result.value.filter, current.signal);
    if (current.signal.aborted) return;
    if (file.data.type !== 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet') {
      throw new Error(tx('exportError'));
    }
    const url = URL.createObjectURL(file.data);
    const link = document.createElement('a');
    link.href = url;
    link.download = 'labor-cost-review.xlsx';
    link.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  } catch (error) {
    if (!current.signal.aborted) exportError.value = error instanceof Error ? error.message : tx('exportError');
  } finally {
    if (!current.signal.aborted) exporting.value = false;
  }
}

watch(() => props.factoryId, () => {
  dateRange.value = [...props.dates];
  process.value = '';
  productId.value = '';
  order.value = '';
  void load();
}, { immediate: true });
onBeforeUnmount(() => {
  query?.abort();
  download?.abort();
});
</script>

<template>
  <section class="labor-review" :aria-label="tx('title')" v-loading="busy">
    <el-form class="review-filters" inline @submit.prevent="load">
      <el-form-item :label="tx('dateRange')">
        <el-date-picker v-model="dateRange" type="daterange" value-format="YYYY-MM-DD"
          :start-placeholder="tx('startDate')" :end-placeholder="tx('endDate')" :range-separator="tx('dateSeparator')" />
      </el-form-item>
      <el-form-item :label="tx('process')">
        <el-input v-model="process" clearable :placeholder="tx('processFilter')" />
      </el-form-item>
      <el-form-item :label="tx('product')">
        <el-input v-model="productId" clearable :placeholder="tx('productFilter')" />
      </el-form-item>
      <el-form-item :label="tx('order')">
        <el-input v-model="order" clearable :placeholder="tx('orderFilter')" />
      </el-form-item>
      <el-form-item>
        <el-button type="primary" native-type="submit" :disabled="!dateRange" :loading="busy">{{ tx('search') }}</el-button>
        <el-button :disabled="!canExport || busy" :loading="exporting" @click="downloadReview">{{ tx('export') }}</el-button>
      </el-form-item>
    </el-form>
    <el-alert v-if="queryError || exportError" :title="queryError || exportError" type="error" :closable="false" show-icon />
    <template v-if="result">
      <p class="review-note">{{ tx('basisNote') }} {{ tx('sourceNote') }}</p>
      <p v-if="result.protectedReportsExcluded" class="review-note">{{ tx('protectedNote') }}</p>
      <p class="review-note">{{ t('production.costLaborReview.snapshot', { time: dataTime }) }}</p>
      <section :aria-label="tx('ruleStatus')">
        <h3 class="review-group-title">{{ tx('ruleStatus') }}</h3>
        <div class="review-metrics">
          <el-card v-for="status in laborReviewStatuses" :key="status" shadow="never">
            <div class="review-label">{{ statusLabel(status) }}</div>
            <strong>{{ number(result.statusCounts[status]) }}</strong>
          </el-card>
        </div>
      </section>
      <section :aria-label="tx('externalStatus')">
        <h3 class="review-group-title">{{ tx('externalStatus') }}</h3>
        <el-card class="review-external-metric" shadow="never">
          <div class="review-label">{{ statusLabel('NO_EXTERNAL_DATA') }}</div>
          <strong>{{ number(result.externalStatusCounts.NO_EXTERNAL_DATA) }}</strong>
        </el-card>
      </section>
      <dl class="review-totals">
        <div v-for="{ key, value } in totals" :key="key">
          <dt>{{ tx(key) }}</dt>
          <dd>{{ amount(value) }}</dd>
        </div>
      </dl>
      <el-table :data="rows" row-key="reportId" :empty-text="tx('empty')" stripe>
        <el-table-column :label="tx('report')" min-width="120">
          <template #default="{ row }">{{ row.reportDate }}<br><small>#{{ row.reportId }}</small></template>
        </el-table-column>
        <el-table-column :label="tx('process')" min-width="115" show-overflow-tooltip>
          <template #default="{ row }">{{ row.processName || row.processId || '—' }}</template>
        </el-table-column>
        <el-table-column :label="tx('product')" min-width="115" show-overflow-tooltip>
          <template #default="{ row }">{{ row.productName || row.productId || '—' }}</template>
        </el-table-column>
        <el-table-column :label="tx('order')" min-width="115" show-overflow-tooltip>
          <template #default="{ row }">{{ row.orderNumber || row.orderId || '—' }}</template>
        </el-table-column>
        <el-table-column :label="tx('reporter')" min-width="110" show-overflow-tooltip>
          <template #default="{ row }">{{ row.reporterName || row.reporterId || '—' }}</template>
        </el-table-column>
        <el-table-column :label="tx('basis')" min-width="90">
          <template #default="{ row }">{{ tx(row.basis) }}</template>
        </el-table-column>
        <el-table-column :label="tx('quantity')" min-width="95" align="right">
          <template #default="{ row }">{{ number(row.goodQuantity) }} {{ row.outputUnit }}</template>
        </el-table-column>
        <el-table-column :label="tx('personHours')" min-width="100" align="right">
          <template #default="{ row }">
            <div>{{ number(row.personHours) }}</div>
            <small v-if="row.workMinutes != null">
              {{ t('production.costLaborReview.duration', { minutes: number(row.workMinutes) }) }}
            </small>
          </template>
        </el-table-column>
        <el-table-column :label="tx('ruleAmount')" min-width="145">
          <template #default="{ row }">
            <div>{{ amount(row.ruleAmount) }}</div>
            <small>{{ statusLabel(row.ruleStatus) }}</small>
          </template>
        </el-table-column>
        <el-table-column :label="tx('externalAmount')" min-width="145">
          <template #default="{ row }">
            <div>{{ amount(row.externalAmount) }}</div>
            <small>{{ statusLabel(row.externalStatus) }}</small>
          </template>
        </el-table-column>
        <el-table-column :label="tx('difference')" min-width="105" align="right">
          <template #default="{ row }">{{ amount(row.difference) }}</template>
        </el-table-column>
      </el-table>
      <el-pagination v-if="result.rows.length > pageSize" v-model:current-page="page"
        class="review-pagination" layout="prev, pager, next" :page-size="pageSize" :total="result.rows.length" />
    </template>
  </section>
</template>

<style scoped>
.labor-review { min-height: 180px; }
.review-filters { display: flex; flex-wrap: wrap; }
.review-filters :deep(.el-input) { width: 160px; }
.review-note, .review-label { color: var(--el-text-color-secondary); }
.review-note { margin-block: 8px; font-size: 13px; }
.review-metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(125px, 1fr)); gap: 8px; margin-block: 12px; }
.review-group-title { margin-block: 12px 8px; font-size: 14px; }
.review-external-metric { width: fit-content; min-width: 125px; }
.review-metrics strong, .review-external-metric strong { font-size: 22px; font-variant-numeric: tabular-nums; }
.review-totals { display: flex; flex-wrap: wrap; gap: 12px 24px; margin-block: 14px; }
.review-totals div { display: flex; gap: 8px; align-items: baseline; }
.review-totals dd { margin: 0; font-weight: 600; }
.review-pagination { justify-content: end; margin-block: 12px; }
</style>
