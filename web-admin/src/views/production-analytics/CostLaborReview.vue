<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { effectiveLocale } from '@/i18n/preferences';
import { useT } from '@/i18n-pilot/useT';
import { usePermissionStore } from '@/store/modules/permission';
import { ApiError } from '@/types/api';
import {
  confirmLaborImport, downloadLaborImportTemplate, exportLaborReview, getLaborReview, laborReviewStatuses, previewLaborImport,
  type LaborImportConfirmation, type LaborImportPreview, type LaborImportPreviewRow, type LaborReviewExternalStatus,
  type LaborReviewFilter, type LaborReviewResult, type LaborReviewStatus, type LaborReviewRow,
} from '@/api/costLaborReview';

const props = defineProps<{ factoryId: string; dates: [string, string] }>();
const { t } = useT();
const permissions = usePermissionStore();
const tx = (key: string) => t(`production.costLaborReview.${key}`);
const statusLabel = (status: LaborReviewStatus | LaborReviewExternalStatus) => tx(status);
function ruleSourceLabel(row: LaborReviewRow) {
  if (!row.ruleSource) return '—';
  if (row.ruleSource !== 'COST_RULE') return tx(row.ruleSource);
  return row.costRuleId
    ? t('production.costLaborReview.costRuleVersion', { id: row.costRuleId, version: row.costRuleVersion })
    : tx('noMatchingCostRule');
}
const dateRange = ref<[string, string] | null>([...props.dates]);
const process = ref('');
const productId = ref('');
const order = ref('');
const result = ref<LaborReviewResult>();
const busy = ref(false);
const exporting = ref(false);
const queryError = ref('');
const exportError = ref('');
const importOpen = ref(false);
const confirmOpen = ref(false);
const importBusy = ref(false);
const importError = ref('');
const selectedFile = ref<File>();
const fileInput = ref<HTMLInputElement>();
const preview = ref<LaborImportPreview>();
const imported = ref<LaborImportConfirmation>();
const page = ref(1);
const pageSize = 30;
let query: AbortController | undefined;
let download: AbortController | undefined;
let importing: AbortController | undefined;
const rows = computed(() => result.value?.rows.slice((page.value - 1) * pageSize, page.value * pageSize) ?? []);
const canExport = computed(() => {
  const applied = result.value?.filter;
  return !!applied && applied.startDate === dateRange.value?.[0] && applied.endDate === dateRange.value?.[1]
    && applied.process === process.value.trim() && applied.productId === productId.value.trim()
    && applied.order === order.value.trim();
});
const canImport = computed(() => result.value?.amountsMasked === false
  && (permissions.canWrite('production') || permissions.canWrite('finance')));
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

async function downloadReview(template = false) {
  if (!result.value || !canExport.value || exporting.value) return;
  const current = new AbortController();
  const fallback = template ? 'importTemplateError' : 'exportError';
  download = current;
  exporting.value = true;
  exportError.value = '';
  try {
    const downloadFile = template ? downloadLaborImportTemplate : exportLaborReview;
    const file = await downloadFile(props.factoryId, result.value.filter, current.signal);
    if (current.signal.aborted) return;
    if (file.data.type !== 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet') {
      throw new Error(tx(fallback));
    }
    const url = URL.createObjectURL(file.data);
    const link = document.createElement('a');
    link.href = url;
    link.download = template ? 'labor-cost-import.xlsx' : 'labor-cost-review.xlsx';
    link.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  } catch (error) {
    if (!current.signal.aborted) exportError.value = error instanceof Error ? error.message : tx(fallback);
  } finally {
    if (!current.signal.aborted) exporting.value = false;
  }
}

function resetImport() {
  importing?.abort();
  importBusy.value = false;
  confirmOpen.value = false;
  selectedFile.value = undefined;
  preview.value = undefined;
  imported.value = undefined;
  importError.value = '';
}

function selectFile(event: Event) {
  const input = event.currentTarget as HTMLInputElement;
  selectedFile.value = input.files?.[0];
  preview.value = undefined;
  imported.value = undefined;
  importError.value = '';
  input.value = '';
}

function importErrorText(error: unknown) {
  if (error instanceof ApiError && error.actionHint) return `${error.message} ${error.actionHint}`;
  return error instanceof Error ? error.message : tx('importError');
}

async function validateFile() {
  if (!selectedFile.value || importBusy.value || !canImport.value) return;
  const current = new AbortController();
  importing = current;
  importBusy.value = true;
  importError.value = '';
  preview.value = undefined;
  imported.value = undefined;
  try {
    const response = await previewLaborImport(props.factoryId, selectedFile.value, current.signal);
    if (!response.success || !response.data) throw new Error(response.message || tx('importError'));
    if (!current.signal.aborted) preview.value = response.data;
  } catch (error) {
    if (!current.signal.aborted) importError.value = importErrorText(error);
  } finally {
    if (!current.signal.aborted) importBusy.value = false;
  }
}

async function saveImport() {
  const token = preview.value?.token;
  if (!token || importBusy.value || !canImport.value) return;
  const current = new AbortController();
  importing = current;
  confirmOpen.value = false;
  importBusy.value = true;
  importError.value = '';
  try {
    const response = await confirmLaborImport(props.factoryId, token, current.signal);
    if (!response.success || !response.data) throw new Error(response.message || tx('importError'));
    if (!current.signal.aborted) {
      imported.value = response.data;
      selectedFile.value = undefined;
    }
  } catch (error) {
    if (!current.signal.aborted) {
      importError.value = importErrorText(error);
      if (error instanceof ApiError && [400, 403, 409].includes(error.status ?? 0)) preview.value = undefined;
    }
  } finally {
    if (!current.signal.aborted) importBusy.value = false;
  }
}

const previewRowClass = ({ row }: { row: LaborImportPreviewRow }) => row.error ? 'import-invalid-row' : '';

watch(() => props.factoryId, () => {
  resetImport();
  importOpen.value = false;
  dateRange.value = [...props.dates];
  process.value = '';
  productId.value = '';
  order.value = '';
  void load();
}, { immediate: true });
onBeforeUnmount(() => {
  query?.abort();
  download?.abort();
  importing?.abort();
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
        <el-button :disabled="!canExport || busy" :loading="exporting" @click="downloadReview()">{{ tx('export') }}</el-button>
        <template v-if="canImport">
          <el-button :disabled="!canExport || busy || exporting" @click="downloadReview(true)">{{ tx('importTemplate') }}</el-button>
          <el-button @click="importOpen = true">{{ tx('importOpen') }}</el-button>
        </template>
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
            <small v-if="row.revocationReason" class="revocation-reason">
              {{ t('production.costLaborRules.reason') }} · {{ t(`production.costLaborRules.${row.revocationReason}`) }}<span
                v-if="row.revocationDetail"> · {{ row.revocationDetail }}</span>
            </small>
          </template>
        </el-table-column>
        <el-table-column :label="tx('ruleSource')" min-width="205">
          <template #default="{ row }">{{ ruleSourceLabel(row) }}</template>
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
    <el-dialog v-model="importOpen" :title="tx('importOpen')" width="min(840px, 94vw)"
      :show-close="!importBusy" :close-on-click-modal="false" :close-on-press-escape="!importBusy"
      @closed="resetImport">
      <p class="review-note">{{ tx('importScope') }}</p>
      <div v-if="!imported" class="import-file">
        <input ref="fileInput" type="file" accept=".xlsx" hidden @change="selectFile">
        <el-button :disabled="importBusy" @click="fileInput?.click()">{{ tx('importFile') }}</el-button>
        <span v-if="selectedFile">{{ selectedFile.name }}</span>
        <el-button :type="preview?.token ? 'default' : 'primary'"
          :disabled="!selectedFile || importBusy" :loading="importBusy && !preview" @click="validateFile">
          {{ tx('importValidate') }}
        </el-button>
      </div>
      <el-alert v-if="importError" :title="importError" type="error" :closable="false" show-icon />
      <template v-if="preview && !imported">
        <el-alert v-if="!preview.token" :title="tx('importInvalid')" type="warning" :closable="false" show-icon />
        <el-table :data="preview.rows" row-key="line" :row-class-name="previewRowClass" max-height="360">
          <el-table-column prop="line" :label="tx('importLine')" width="86" />
          <el-table-column :label="tx('order')" min-width="120">
            <template #default="{ row }">{{ row.planNumber || row.planId || '—' }}</template>
          </el-table-column>
          <el-table-column :label="tx('importBefore')" min-width="130" align="right">
            <template #default="{ row }">{{ amount(row.before) }}</template>
          </el-table-column>
          <el-table-column :label="tx('importAfter')" min-width="130" align="right">
            <template #default="{ row }">{{ amount(row.after) }}</template>
          </el-table-column>
          <el-table-column :label="tx('importIssues')" min-width="220">
            <template #default="{ row }">
              <template v-if="row.error"><strong>{{ row.error }}</strong><br>{{ row.hint }}</template>
              <template v-else>—</template>
            </template>
          </el-table-column>
        </el-table>
      </template>
      <template v-if="imported">
        <el-alert :title="t('production.costLaborReview.importSaved', { count: imported.rows.length })"
          type="success" :closable="false" show-icon />
        <el-table :data="imported.rows" row-key="line" max-height="360">
          <el-table-column prop="line" :label="tx('importLine')" width="86" />
          <el-table-column :label="tx('order')" min-width="140">
            <template #default="{ row }">{{ preview?.rows.find(entry => entry.line === row.line)?.planNumber || row.planId }}</template>
          </el-table-column>
          <el-table-column :label="tx('importSavedAmount')" min-width="130" align="right">
            <template #default="{ row }">{{ amount(row.actualLaborCost) }}</template>
          </el-table-column>
        </el-table>
      </template>
      <template #footer>
        <el-button :disabled="importBusy" @click="importOpen = false">{{ tx('importClose') }}</el-button>
        <el-button v-if="!imported" type="primary" :disabled="!preview?.token || importBusy || !canImport"
          @click="confirmOpen = true">{{ tx('importConfirm') }}</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="confirmOpen" :title="tx('importConfirm')" width="min(480px, 94vw)" append-to-body>
      <p v-if="preview">{{ t('production.costLaborReview.importConfirmSummary', {
        count: preview.changeCount, total: amount(preview.total),
      }) }}</p>
      <p class="review-note">{{ tx('importScope') }}</p>
      <template #footer>
        <el-button @click="confirmOpen = false">{{ tx('importBack') }}</el-button>
        <el-button type="primary" @click="saveImport">{{ tx('importApply') }}</el-button>
      </template>
    </el-dialog>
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
.revocation-reason { display: block; }
.review-pagination { justify-content: end; margin-block: 12px; }
.import-file { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; margin-block: 16px; }
:deep(.import-invalid-row) { --el-table-tr-bg-color: var(--el-color-danger-light-9); }
</style>
