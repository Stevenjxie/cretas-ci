<script setup lang="ts">
import { ListColumnSelector, useBusinessTableColumns } from '@/components/list';
import { CompatButton, CompatInput, CompatPagination, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { computed, onMounted, ref } from 'vue';
import { Refresh } from '@element-plus/icons-vue';
import { get } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { handleCatchError } from '@/utils/errorToast';

interface MaterialReturnRecord {
  id: string;
  requisitionId: string;
  // 防呆 Rule 2 (fool-proof-design): 后端 (ProductionMaterialReturnController) 已批量解析裸 GUID
  // 为人类可读名称, 前端只展示 requisitionNo/materialName/batchNumber, 不再显 UUID。
  requisitionNo?: string;
  requisitionItemId: string;
  materialTypeId: string;
  materialName?: string;
  materialBatchId: string;
  batchNumber?: string;
  returnQuantity: number | string;
  returnStatus: string;
  createdAt?: string | null;
}

const authStore = useAuthStore();
const factoryId = computed(() => authStore.factoryId);

const loading = ref(false);
const tableData = ref<MaterialReturnRecord[]>([]);
// 防呆 Rule 2: 搜索框改按需求单号 (人话) 查询, 不再要求仓管员手填需求单 UUID。
const requisitionNo = ref('');
const pagination = ref({ page: 1, size: 10, total: 0 });

onMounted(loadData);

function formatDateTime(value?: string | null): string {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '-';
}

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const params: Record<string, unknown> = {
      page: pagination.value.page - 1,
      size: pagination.value.size,
    };
    if (requisitionNo.value.trim()) params.requisitionNo = requisitionNo.value.trim();
    const res = await get(`/${factoryId.value}/production-material-returns`, { params });
    if (res.success) {
      const data = res.data || {};
      tableData.value = data.content || [];
      pagination.value.total = data.totalElements || 0;
    }
  } catch (e) {
    handleCatchError(e, t('factory.material_returns_list.display_0ad21b62e95f'));
  } finally {
    loading.value = false;
  }
}

function handleSearch() {
  pagination.value.page = 1;
  loadData();
}

function handlePageChange(page: number) {
  pagination.value.page = page;
  loadData();
}

const tableDisplay = useBusinessTableColumns({
  storageKey: 'factory-material-returns-list-0-columns',
  columns: () => [
    { key: 'requisitionNo', get label() { return t('factory.material_returns_list.label_c6683012f4fe'); } },
    { key: 'material', get label() { return t('factory.material_returns_list.label_fa53c33f04aa'); } },
    { key: 'batch', get label() { return t('factory.material_returns_list.label_cb5386f1a98a'); } },
    { key: 'returnQuantity', get label() { return t('factory.material_returns_list.label_99f82399cd54'); } },
    { key: 'returnStatus', get label() { return t('factory.material_returns_list.label_6320b4a8722a'); } },
  ],
  defaults: ['requisitionNo', 'material', 'batch', 'returnQuantity', 'returnStatus'],
  max: 5,
});
const { visibleKeys: tableDisplayKeys, columns: tableDisplayColumns } = tableDisplay;
</script>

<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>{{ t('factory.material_returns_list.text_b2195b3972d2') }}</h2>
        <span class="page-subtitle">{{ t('factory.material_returns_list.text_8f9993100fe7') }}</span>
      </div>
      <div class="header-actions">
        <CompatInput v-model="requisitionNo" clearable :placeholder="t('factory.material_returns_list.placeholder_45fee489efa5')" class="filter-input" @keyup.enter="handleSearch" />
        <UButton color="primary" @click="handleSearch">{{ t('factory.material_returns_list.action_bcd6771e08ec') }}</UButton>
        <CompatButton :icon="Refresh" @click="loadData">{{ t('factory.material_returns_list.action_aee887434131') }}</CompatButton>
      </div>
    </div>

    <UCard  class="content-card">
      <div class="mb-2 flex justify-end">
        <ListColumnSelector
          v-model="tableDisplayKeys"
          :columns="tableDisplayColumns"
          :max="5"
          @reset="tableDisplay.reset"
        />
      </div>
      <CompatTable class="business-list-table" :loading="loading" :data="tableData" border stripe>
        <CompatTableColumn key="createdAt" prop="createdAt" :label="t('factory.material_returns_list.label_45e03e436ed0')" width="160">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('requisitionNo')" key="requisitionNo" :label="t('factory.material_returns_list.label_c6683012f4fe')" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.requisitionNo || row.requisitionId }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('material')" key="material" :label="t('factory.material_returns_list.label_fa53c33f04aa')" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">{{ row.materialName || row.materialTypeId }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('batch')" key="batch" :label="t('factory.material_returns_list.label_cb5386f1a98a')" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ row.batchNumber || row.materialBatchId }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('returnQuantity')" key="returnQuantity" prop="returnQuantity" :label="t('factory.material_returns_list.label_99f82399cd54')" width="120" align="right" />
        <CompatTableColumn v-if="tableDisplay.isVisible('returnStatus')" key="returnStatus" prop="returnStatus" :label="t('factory.material_returns_list.label_6320b4a8722a')" width="110" align="center">
          <template #default="{ row }">
            <CompatTag size="small" :type="row.returnStatus === 'EXECUTED' ? 'success' : 'warning'">
              {{ row.returnStatus === 'EXECUTED' ? t('factory.material_returns_list.text_5f4d7cf2c82d') : row.returnStatus }}
            </CompatTag>
          </template>
        </CompatTableColumn>
      </CompatTable>

      <div class="pagination-wrapper">
        <CompatPagination
          v-model:current-page="pagination.page"
          :page-size="pagination.size"
          :total="pagination.total"
          layout="total, prev, pager, next"
          @current-change="handlePageChange"
        />
      </div>
    </UCard>
  </div>
</template>

<style lang="scss" scoped>
.page-container {
  padding: 20px;
}

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 16px;

  h2 {
    margin: 0;
    color: #1a2332;
    font-size: 20px;
    font-weight: 600;
  }
}

.page-subtitle {
  display: block;
  margin-top: 4px;
  color: #7a8599;
  font-size: 13px;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.filter-input {
  width: 240px;
}

.content-card {
  border-radius: 10px;
}

.pagination-wrapper {
  display: flex;
  justify-content: flex-end;
  margin-top: 16px;
}
</style>
