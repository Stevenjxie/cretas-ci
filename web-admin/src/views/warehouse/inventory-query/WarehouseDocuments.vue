<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { get } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { localizedUnit } from '@/utils/localizedUnit';
import { exportTableToExcel } from '@/utils/tableFormatters';
import { ElMessage } from 'element-plus';

interface DocumentRow {
  documentNumber: string | null;
  documentType: string;
  direction: string;
  warehouseName: string | null;
  status: string;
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

const typeLabels: Record<string, string> = {
  PURCHASE_RECEIPT: '采购入库', TRANSFER: '调拨', STOCKTAKE: '盘点', DISPOSAL: '报损',
  PRODUCTION_RECEIPT: '生产入库', SALES_SHIPMENT: '销售出库',
};
const directionLabels: Record<string, string> = { IN: '入', OUT: '出', NONE: '无库存差异' };
const statusLabels: Record<string, string> = {
  DRAFT: '草稿', PENDING: '待审批', PENDING_APPROVAL: '待审批', REQUESTED: '已申请',
  APPROVED: '已审批', REJECTED: '已驳回', SHIPPED: '已发货', IN_TRANSIT: '在途',
  RECEIVED: '已收货', CONFIRMED: '已确认', COMPLETED: '已完成', CANCELLED: '已取消',
  INITIATED: '已发起', COUNTING: '盘点中', SUBMITTED: '已提交', APPLIED: '已应用',
  DELIVERED: '已送达', SIGNED: '已签收', QC_PENDING: '待质检',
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
    throw new Error(response.message || '单据查询失败');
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
    if (id === requestId) error.value = failure instanceof Error ? failure.message : '单据查询失败';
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
    if (!response.success || !response.data) throw new Error('仓库列表加载失败');
    warehouses.value = response.data;
  } catch {
    if (factoryId === auth.factoryId) ElMessage.error('仓库列表加载失败');
  }
}, { immediate: true });

const columns: { field: keyof DocumentRow; label: string; width: number }[] = [
  { field: 'documentNumber', label: '单号', width: 170 },
  { field: 'documentType', label: '单据类型', width: 110 },
  { field: 'direction', label: '方向', width: 110 },
  { field: 'warehouseName', label: '仓库', width: 140 },
  { field: 'status', label: '状态', width: 100 },
  { field: 'documentDate', label: '日期', width: 116 },
  { field: 'quantity', label: '数量', width: 100 },
  { field: 'unit', label: '单位', width: 80 },
];
const amountColumn = { field: 'amount', label: '金额', width: 110 } as const;
const visibleColumns = computed(() => result.value?.showAmount ? [...columns, amountColumn] : columns);
const tableRows = computed(() => result.value?.rows.map(row => displayRow(row, result.value?.showAmount === true)) ?? []);
const tableWidth = computed(() => visibleColumns.value.reduce((width, column) => width + column.width, 0));

function displayRow(row: DocumentRow, showAmount: boolean) {
  const { amount, ...fields } = row;
  return {
    ...fields,
    documentType: typeLabels[row.documentType] ?? row.documentType,
    direction: directionLabels[row.direction] ?? row.direction,
    status: statusLabels[row.status] ?? row.status,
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
          showAmount ? [...columns, amountColumn] : columns, 'warehouse-documents');
        return;
      }
    }
    ElMessage.error('结果超过 10,000 行，请缩小查询期间后导出。');
  } catch {
    ElMessage.error('单据导出失败，请重试。');
  } finally {
    exporting.value = false;
  }
}
</script>

<template>
  <section class="document-query" aria-label="单据查询">
    <el-card shadow="never">
      <form class="filters" @submit.prevent="search">
        <div class="filter">
          <label for="document-warehouse">仓库</label>
          <el-select id="document-warehouse" v-model="warehouseId" placeholder="全部仓库" clearable>
            <el-option v-for="warehouse in warehouses" :key="warehouse.id"
              :label="warehouse.name" :value="warehouse.id" />
          </el-select>
        </div>
        <div class="filter">
          <label for="document-from">开始日期</label>
          <el-date-picker id="document-from" v-model="from" type="date" value-format="YYYY-MM-DD" placeholder="不限" />
        </div>
        <div class="filter">
          <label for="document-to">结束日期</label>
          <el-date-picker id="document-to" v-model="to" type="date" value-format="YYYY-MM-DD" placeholder="不限" />
        </div>
        <div class="actions">
          <el-button type="primary" native-type="submit" :disabled="invalidPeriod" :loading="loading">查询</el-button>
          <el-button :disabled="loading" @click="clearFilters">重置</el-button>
          <el-button :loading="exporting" :disabled="loading || !result?.rows.length" @click="exportDocuments">导出 Excel</el-button>
        </div>
      </form>
      <el-alert v-if="invalidPeriod" title="结束日期须等于或晚于开始日期" type="error" :closable="false" show-icon />
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
      <div v-loading="loading" class="document-table-scroll" role="region" aria-label="单据列表" tabindex="0">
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
              <td :colspan="visibleColumns.length" class="document-empty">暂无符合条件的单据</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="result?.hasNext || currentPage > 0" class="page-controls">
        <el-button :disabled="loading || !applied || currentPage === 0"
          @click="applied && load(applied, currentPage - 1)">上一页</el-button>
        <span>第 {{ currentPage + 1 }} 页</span>
        <el-button :disabled="loading || !applied || !result?.hasNext"
          @click="applied && load(applied, currentPage + 1)">下一页</el-button>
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
