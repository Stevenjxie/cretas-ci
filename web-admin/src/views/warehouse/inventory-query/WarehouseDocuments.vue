<script setup lang="ts">
import { useFinishedGoodsDisplay } from '@/utils/finishedGoodsDisplay';
const { stockLabel } = useFinishedGoodsDisplay();
import { computed, ref, watch } from 'vue';
import { get } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { localizedUnit } from '@/utils/localizedUnit';
import { SALES_DELIVERY_STATUS_LABELS } from '@/utils/enumDisplay';
import { exportTableToExcel } from '@/utils/tableFormatters';
import { ElMessage } from 'element-plus';
import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

interface DocumentRow {
  documentNumber: string | null;
  documentType: string;
  direction: string;
  warehouseName: string | null;
  status: string;
  qualityStatuses?: string[];
  documentDate: string | null;
  quantity: number | null;
  unit: string | null;
  amount?: number;
}

interface DocumentPage {
  rows: DocumentRow[];
  hasNext: boolean;
  showAmount: boolean;
}

interface Search {
  factoryId: string;
  warehouseId: string;
  from: string;
  to: string;
}

const typeKeys: Record<string, string> = {
  PURCHASE_RECEIPT: 'warehouse.documents.type.PURCHASE_RECEIPT', TRANSFER: 'warehouse.documents.type.TRANSFER', STOCKTAKE: 'warehouse.documents.type.STOCKTAKE', DISPOSAL: 'warehouse.documents.type.DISPOSAL',
  PRODUCTION_RECEIPT: 'warehouse.documents.type.PRODUCTION_RECEIPT', SALES_SHIPMENT: 'warehouse.documents.type.SALES_SHIPMENT',
};
const directionKeys: Record<string, string> = { IN: 'warehouse.documents.movement.IN', OUT: 'warehouse.documents.movement.OUT', NONE: 'warehouse.documents.movement.NONE' };
const statusKeys: Record<string, string> = {
  DRAFT: 'warehouse.documents.state.DRAFT', PENDING: 'warehouse.documents.state.PENDING_APPROVAL', PENDING_APPROVAL: 'warehouse.documents.state.PENDING_APPROVAL', REQUESTED: 'warehouse.documents.state.REQUESTED',
  APPROVED: 'warehouse.documents.state.APPROVED', REJECTED: 'warehouse.documents.state.REJECTED', SHIPPED: 'warehouse.documents.state.SHIPPED', IN_TRANSIT: 'warehouse.documents.state.IN_TRANSIT',
  RECEIVED: 'warehouse.documents.state.RECEIVED', CONFIRMED: 'warehouse.documents.state.CONFIRMED', COMPLETED: 'warehouse.documents.state.COMPLETED', CANCELLED: 'warehouse.documents.state.CANCELLED',
  INITIATED: 'warehouse.documents.state.INITIATED', COUNTING: 'warehouse.documents.state.COUNTING', SUBMITTED: 'warehouse.documents.state.SUBMITTED', APPLIED: 'warehouse.documents.state.APPLIED',
  DELIVERED: 'warehouse.documents.state.DELIVERED', SIGNED: 'warehouse.documents.state.SIGNED', QC_PENDING: 'warehouse.documents.state.QC_PENDING',
};

const auth = useAuthStore();
const warehouses = ref<Array<{ id: string; name: string }>>([]);
const warehouseId = ref('');
const from = ref('');
const to = ref('');
const applied = ref<Search>();
const currentPage = ref(0);
const result = ref<DocumentPage>();
const loading = ref(false);
const exporting = ref(false);
const error = ref('');
const invalidPeriod = computed(() => !!from.value && !!to.value && from.value > to.value);
let requestId = 0;

async function fetchPage(search: Search, page: number, size: number): Promise<DocumentPage> {
  const { factoryId, ...filters } = search;
  const params = new URLSearchParams({ page: String(page), size: String(size) });
  Object.entries(filters).forEach(([key, value]) => { if (value) params.set(key, value); });
  const response = await get<DocumentPage>(
    `/${encodeURIComponent(factoryId)}/inventory/documents?${params}`,
  );
  if (!response.success || !response.data || !Array.isArray(response.data.rows)) {
    throw new Error(response.message || t('warehouse.documents.queryFailed'));
  }
  return response.data;
}

async function load(search: Search, page = 0) {
  const id = ++requestId;
  loading.value = true;
  error.value = '';
  result.value = undefined;
  try {
    const response = await fetchPage(search, page, 50);
    if (id !== requestId) return;
    result.value = response;
    applied.value = search;
    currentPage.value = page;
  } catch (failure) {
    if (id === requestId) error.value = failure instanceof Error ? failure.message : t('warehouse.documents.queryFailed');
  } finally {
    if (id === requestId) loading.value = false;
  }
}

function search() {
  if (invalidPeriod.value || !auth.factoryId) return;
  void load({ factoryId: auth.factoryId, warehouseId: warehouseId.value, from: from.value, to: to.value });
}

function clearFilters() {
  warehouseId.value = '';
  from.value = '';
  to.value = '';
  search();
}

watch(() => auth.factoryId, async (factoryId) => {
  ++requestId;
  applied.value = undefined;
  result.value = undefined;
  warehouses.value = [];
  clearFilters();
  if (!factoryId) {
    loading.value = false;
    return;
  }
  try {
    const response = await get<Array<{ id: string; name: string }>>(
      `/${encodeURIComponent(factoryId)}/inventory/warehouses`,
    );
    if (factoryId !== auth.factoryId) return;
    if (!response.success || !response.data) throw new Error(t('warehouse.documents.warehouseListFailed'));
    warehouses.value = response.data;
  } catch {
    if (factoryId === auth.factoryId) ElMessage.error(t('warehouse.documents.warehouseListFailed'));
  }
}, { immediate: true });

const columns = computed<{ field: keyof DocumentRow; label: string; width: number }[]>(() => [
  { field: 'documentNumber', label: t('warehouse.documents.documentNumber'), width: 170 },
  { field: 'documentType', label: t('warehouse.documents.documentType'), width: 110 },
  { field: 'direction', label: t('warehouse.documents.direction'), width: 110 },
  { field: 'warehouseName', label: t('warehouse.documents.warehouse'), width: 140 },
  { field: 'status', label: t('warehouse.documents.status'), width: 100 },
  { field: 'documentDate', label: t('warehouse.documents.documentDate'), width: 116 },
  { field: 'quantity', label: t('warehouse.documents.quantity'), width: 100 },
  { field: 'unit', label: t('warehouse.documents.unit'), width: 80 },
]);
const amountColumn = computed(() => ({ field: 'amount', label: t('warehouse.documents.amount'), width: 110 } as const));
const visibleColumns = computed(() => result.value?.showAmount ? [...columns.value, amountColumn.value] : columns.value);
const tableRows = computed(() => result.value?.rows.map(row => displayRow(row, result.value?.showAmount === true)) ?? []);
const tableWidth = computed(() => visibleColumns.value.reduce((width, column) => width + column.width, 0));

function translateCode(keys: Record<string, string>, code: string): string {
  return Object.hasOwn(keys, code) ? t(keys[code]) : code;
}

function displayRow(row: DocumentRow, showAmount: boolean) {
  const { amount, ...fields } = row;
  return {
    ...fields,
    documentType: translateCode(typeKeys, row.documentType),
    direction: translateCode(directionKeys, row.direction),
    status: [
      row.documentType === 'SALES_SHIPMENT' && Object.hasOwn(SALES_DELIVERY_STATUS_LABELS, row.status)
        ? SALES_DELIVERY_STATUS_LABELS[row.status]
        : translateCode(statusKeys, row.status),
      ...(row.qualityStatuses ?? []).map(stockLabel),
    ].join(' · '),
    unit: localizedUnit(row.unit ?? ''),
    ...(showAmount ? { amount } : {}),
  };
}

async function exportDocuments() {
  const snapshot = applied.value;
  if (!snapshot || !result.value?.rows.length || loading.value || exporting.value) return;
  const id = requestId;
  let showAmount = result.value.showAmount;
  exporting.value = true;
  try {
    const rows: DocumentRow[] = [];
    const size = 200;
    const maxPages = 50;
    for (let page = 0; page < maxPages; page++) {
      const data = await fetchPage(snapshot, page, size);
      if (id !== requestId || snapshot.factoryId !== auth.factoryId) return;
      showAmount &&= data.showAmount;
      rows.push(...data.rows);
      if (!data.hasNext) {
        await exportTableToExcel(rows.map(row => displayRow(row, showAmount)),
          showAmount ? [...columns.value, amountColumn.value] : columns.value, 'warehouse-documents');
        return;
      }
    }
    ElMessage.error(t('warehouse.documents.exportLimit'));
  } catch {
    ElMessage.error(t('warehouse.documents.exportFailed'));
  } finally {
    exporting.value = false;
  }
}
</script>

<template>
  <section class="document-query" :aria-label="t('warehouse.documents.title')">
    <el-card shadow="never">
      <form class="filters" @submit.prevent="search">
        <div class="filter">
          <label for="document-warehouse">{{ t('warehouse.documents.warehouse') }}</label>
          <el-select id="document-warehouse" v-model="warehouseId" :placeholder="t('warehouse.documents.allWarehouses')" clearable>
            <el-option v-for="warehouse in warehouses" :key="warehouse.id"
              :label="warehouse.name" :value="warehouse.id" />
          </el-select>
        </div>
        <div class="filter">
          <label for="document-from">{{ t('warehouse.documents.startDate') }}</label>
          <el-date-picker id="document-from" v-model="from" type="date" value-format="YYYY-MM-DD" :placeholder="t('warehouse.documents.anyDate')" />
        </div>
        <div class="filter">
          <label for="document-to">{{ t('warehouse.documents.endDate') }}</label>
          <el-date-picker id="document-to" v-model="to" type="date" value-format="YYYY-MM-DD" :placeholder="t('warehouse.documents.anyDate')" />
        </div>
        <div class="actions">
          <el-button type="primary" native-type="submit" :disabled="invalidPeriod" :loading="loading">{{ t('warehouse.documents.search') }}</el-button>
          <el-button :disabled="loading" @click="clearFilters">{{ t('warehouse.documents.reset') }}</el-button>
          <el-button :loading="exporting" :disabled="loading || !result?.rows.length" @click="exportDocuments">{{ t('warehouse.documents.exportExcel') }}</el-button>
        </div>
      </form>
      <el-alert v-if="invalidPeriod" :title="t('warehouse.documents.invalidPeriod')" type="error" :closable="false" show-icon />
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
      <div v-loading="loading" class="document-table-scroll" role="region" :aria-label="t('warehouse.documents.list')" tabindex="0">
        <table class="document-table" :style="{ minWidth: `${tableWidth}px` }">
          <colgroup>
            <col v-for="column in visibleColumns" :key="column.field" :style="{ width: `${column.width}px` }" />
          </colgroup>
          <thead>
            <tr><th v-for="column in visibleColumns" :key="column.field" scope="col">{{ column.label }}</th></tr>
          </thead>
          <tbody>
            <tr v-for="(row, index) in tableRows" :key="index">
              <td v-for="column in visibleColumns" :key="column.field" :title="String(row[column.field] ?? '')">
                {{ row[column.field] ?? '—' }}
              </td>
            </tr>
            <tr v-if="!loading && tableRows.length === 0">
              <td :colspan="visibleColumns.length" class="document-empty">{{ t('warehouse.documents.noResults') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="result?.hasNext || currentPage > 0" class="page-controls">
        <el-button :disabled="loading || !applied || currentPage === 0"
          @click="applied && load(applied, currentPage - 1)">{{ t('warehouse.documents.previousPage') }}</el-button>
        <span>{{ t('warehouse.documents.page', { page: currentPage + 1 }) }}</span>
        <el-button :disabled="loading || !applied || !result?.hasNext"
          @click="applied && load(applied, currentPage + 1)">{{ t('warehouse.documents.nextPage') }}</el-button>
      </div>
    </el-card>
  </section>
</template>

<style scoped>
.document-query { min-width: 0; }
.filters { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 12px; margin-bottom: 16px; }
.filter { display: grid; gap: 4px; width: 160px; min-width: 0; }
.filter :deep(.el-date-editor) { width: 100%; }
.actions, .page-controls { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.actions :deep(.el-button + .el-button), .page-controls :deep(.el-button + .el-button) { margin-left: 0; }
.page-controls { margin-top: 12px; justify-content: flex-end; }
.el-alert { margin-bottom: 12px; }
.document-table-scroll { overflow-x: auto; }
.document-table { width: 100%; border-collapse: collapse; table-layout: fixed; }
.document-table th, .document-table td {
  padding: 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
  text-align: left;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.document-table th { color: var(--el-text-color-secondary); background: var(--el-fill-color-light); }
.document-table tbody tr:nth-child(even) { background: var(--el-fill-color-lighter); }
.document-table .document-empty { text-align: center; color: var(--el-text-color-secondary); }
@media (max-width: 600px) {
  .filter { width: calc(50% - 6px); }
  .filter:first-child { width: 100%; }
}
</style>
