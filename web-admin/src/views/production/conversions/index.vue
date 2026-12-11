<script setup lang="ts">
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { ref, computed, onMounted } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get, post, put, del } from '@/api/request';

import type { CsTableColumn as TableColumn } from '@/types/csTable';
import ConceptDisambiguationAlert from '@/components/common/ConceptDisambiguationAlert.vue';
import type { TableRow } from '@/types/api';
import {
  PROCESS_SECRET_LABEL,
  isProcessSecretHidden,
  isProcessSecretRow,
  processSecretMessage,
} from '@/utils/processSecretField';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('production'));

const loading = ref(false);
const tableData = ref<TableRow[]>([]);
const pagination = ref({ page: 1, size: 10, total: 0 });
const searchKeyword = ref('');

// 对话框
const dialogVisible = ref(false);
const dialogLoading = ref(false);
const isEdit = ref(false);
const conversionForm = ref({
  id: '',
  materialTypeId: '',
  productTypeId: '',
  conversionRate: 0,
  wastageRate: 0,
  notes: ''
});
const columns: TableColumn<TableRow>[] = [
  { accessorKey: 'materialTypeName', header: '原料类型' },
  { id: 'product', header: '产品类型' },
  { id: 'rate', header: '转换率' },
  { id: 'wastage', header: '损耗率' },
  { accessorKey: 'notes', header: '备注' },
  { accessorKey: 'updatedAt', header: '更新时间' },
  { id: 'actions', header: '操作' },
];
const sizeItems = [10, 20, 50, 100].map(n => ({ label: `${n} 条/页`, value: n }));
const deleteVisible = ref(false);
const deleting = ref(false);
const deleteTarget = ref<TableRow | null>(null);
const materialTypes = ref<TableRow[]>([]);
const productTypes = ref<TableRow[]>([]);

onMounted(() => {
  loadData();
  loadMaterialTypes();
  loadProductTypes();
});

async function loadData() {
  if (!factoryId.value) return;

  loading.value = true;
  try {
    const response = await get(`/${factoryId.value}/conversions`, {
      params: {
        page: pagination.value.page,
        size: pagination.value.size,
        keyword: searchKeyword.value || undefined
      }
    });
    if (response.success && response.data) {
      tableData.value = response.data.content || [];
      pagination.value.total = response.data.totalElements || 0;
    }
  } catch (error) {
    // Interceptor already shows specific sticky toast for ApiError.
    console.error('加载失败:', error);
  } finally {
    loading.value = false;
  }
}

async function loadMaterialTypes() {
  if (!factoryId.value) return;
  try {
    const response = await get(`/${factoryId.value}/raw-material-types/active`);
    if (response.success && response.data) {
      materialTypes.value = Array.isArray(response.data) ? response.data : (response.data.content || []);
    }
  } catch (error) {
    console.error('加载原料类型失败:', error);
  }
}

async function loadProductTypes() {
  if (!factoryId.value) return;
  try {
    const response = await get(`/${factoryId.value}/product-types`);
    if (response.success && response.data) {
      productTypes.value = response.data.content || response.data || [];
    }
  } catch (error) {
    console.error('加载产品类型失败:', error);
  }
}

function handleSearch() {
  pagination.value.page = 1;
  loadData();
}

function handleRefresh() {
  searchKeyword.value = '';
  pagination.value.page = 1;
  loadData();
}

function handlePageChange(page: number) {
  pagination.value.page = page;
  loadData();
}

function handleSizeChange(size: number) {
  pagination.value.size = size;
  pagination.value.page = 1;
  loadData();
}

function handleCreate() {
  isEdit.value = false;
  conversionForm.value = {
    id: '',
    materialTypeId: '',
    productTypeId: '',
    conversionRate: 0,
    wastageRate: 0,
    notes: ''
  };
  dialogVisible.value = true;
}

function handleEdit(row: TableRow) {
  isEdit.value = true;
  conversionForm.value = {
    id: row.id,
    materialTypeId: row.materialTypeId,
    productTypeId: row.productTypeId,
    conversionRate: row.conversionRate,
    wastageRate: row.wastageRate || 0,
    notes: row.notes || ''
  };
  dialogVisible.value = true;
}

async function submitForm() {
  // 防呆 Rule 2: 逐字段提示缺什么, 不再用 generic "请填写完整信息"
  if (!conversionForm.value.materialTypeId) {
    ElMessage.warning(t('production.conversions_index.message_c23b611e58ad'));
    return;
  }
  if (!conversionForm.value.productTypeId) {
    ElMessage.warning(t('production.conversions_index.message_7ddb27f93df1'));
    return;
  }
  if (!conversionForm.value.conversionRate) {
    ElMessage.warning(t('production.conversions_index.message_8eb6f9428368'));
    return;
  }

  dialogLoading.value = true;
  try {
    let response;
    if (isEdit.value) {
      response = await put(`/${factoryId.value}/conversions/${conversionForm.value.id}`, conversionForm.value);
    } else {
      response = await post(`/${factoryId.value}/conversions`, conversionForm.value);
    }
    if (response.success) {
      ElMessage.success(isEdit.value ? t('production.conversions_index.message_7c0d2664869c') : t('production.conversions_index.message_1ab62884f4ee'));
      dialogVisible.value = false;
      loadData();
    } else {
      ElMessage.error(response.message || t('production.conversions_index.message_0c3b4cf7aa25'));
    }
  } catch (error) {
    // Interceptor already shows specific sticky toast; debug-only log.
    console.error('[提交失败]', error);
  } finally {
    dialogLoading.value = false;
  }
}

function handleDelete(row: TableRow) {
  deleteTarget.value = row;
  deleteVisible.value = true;
}

async function doDelete() {
  if (!deleteTarget.value) return;
  deleting.value = true;
  try {
    const response = await del(`/${factoryId.value}/conversions/${deleteTarget.value.id}`);
    if (response.success) {
      ElMessage.success(t('production.conversions_index.message_5223f91b9670'));
      deleteVisible.value = false;
      loadData();
    } else {
      ElMessage.error(response.message || t('production.conversions_index.message_c228558cf257'));
    }
  } catch (error) {
    // Interceptor shows specific toast; debug-only log.
    console.error('[失败]', error);
  } finally {
    deleting.value = false;
  }
}
</script>

<template>
  <div class="page-wrapper">
    <ConceptDisambiguationAlert
      here-name="转换率配置"
      here="单一原料 → 单一成品的「出成率」（如 1kg 冻猪蹄 → 600g 卤猪蹄，60%）"
      other-name="生产管理 → BOM 成本管理"
      other="一个成品需要哪些原料、各多少量、成本如何拆分（多对多 + 成本核算）"
      other-path="/production/bom"
    />

    <div class="cs-page-head">
      <div>
        <h2>{{ t('production.conversions_index.text_9c5c2ef5e5b5') }}</h2>
        <p>{{ t('production.conversions_index.text_76e547a8fa54') }} {{ pagination.total }} {{ t('production.conversions_index.text_6016bf63b0ff') }}</p>
      </div>
      <UButton v-if="canWrite" icon="i-lucide-plus" data-testid="conversion-create" @click="handleCreate">{{ t('production.conversions_index.action_6ffb181775bf') }}</UButton>
    </div>

    <section class="cs-card">
      <div class="cs-card-head">
        <UInput
          v-model="searchKeyword"
          icon="i-lucide-search"
          :placeholder="t('production.conversions_index.placeholder_3df20c623da0')"
          class="w-72"
          @keyup.enter="handleSearch"
        />
        <UButton icon="i-lucide-search" @click="handleSearch">{{ t('production.conversions_index.action_44ce7ae909bb') }}</UButton>
        <UButton icon="i-lucide-rotate-ccw" color="neutral" variant="outline" @click="handleRefresh">{{ t('production.conversions_index.action_cb5d682bac3d') }}</UButton>
      </div>

      <UTable :data="tableData" :columns="columns" :loading="loading" class="cs-table">
        <template #empty>{{ t('production.conversions_index.text_497c85690c4c') }}</template>
        <template #product-cell="{ row }">{{ row.original.productTypeName || row.original.productName || row.original.productTypeId || '-' }}</template>
        <template #rate-cell="{ row }">
          <span v-if="isProcessSecretHidden(row.original, 'conversionRate')" :title="processSecretMessage(row.original)">
            <UBadge color="neutral" variant="outline">{{ PROCESS_SECRET_LABEL }}</UBadge>
          </span>
          <span v-else class="num">{{ (row.original.conversionRate * 100).toFixed(1) }}%</span>
        </template>
        <template #wastage-cell="{ row }">
          <span v-if="isProcessSecretHidden(row.original, 'wastageRate')" :title="processSecretMessage(row.original)">
            <UBadge color="neutral" variant="outline">{{ PROCESS_SECRET_LABEL }}</UBadge>
          </span>
          <span v-else class="num">{{ ((row.original.wastageRate || 0) * 100).toFixed(1) }}%</span>
        </template>
        <template #actions-cell="{ row }">
          <!-- 工艺保密: 转换率已隐藏的行不能在这里改 (否则会把空值 / 0 存回去), 需保密负责人授权 -->
          <span v-if="canWrite && isProcessSecretRow(row.original)" :title="processSecretMessage(row.original)">
            <UBadge color="neutral" variant="outline">{{ t('production.conversions_index.text_716ee2611694') }}</UBadge>
          </span>
          <div v-else-if="canWrite" class="row-actions">
            <UButton size="xs" variant="link" icon="i-lucide-pencil" @click="handleEdit(row.original)">{{ t('production.conversions_index.action_051836569928') }}</UButton>
            <UButton size="xs" variant="link" color="error" icon="i-lucide-trash-2" @click="handleDelete(row.original)">{{ t('production.conversions_index.action_2f9daa828907') }}</UButton>
          </div>
        </template>
      </UTable>

      <div class="pagination-wrapper">
        <span class="total">{{ t('production.conversions_index.text_76e547a8fa54') }} {{ pagination.total }} {{ t('production.conversions_index.text_f004f1d84cf9') }}</span>
        <USelect v-model="pagination.size" :items="sizeItems" class="w-28" @update:model-value="handleSizeChange" />
        <UPagination v-model:page="pagination.page" :items-per-page="pagination.size" :total="pagination.total" show-edges :sibling-count="1" @update:page="handlePageChange" />
      </div>
    </section>

    <!-- 编辑弹窗 -->
    <UModal v-model:open="dialogVisible" :title="isEdit ? t('production.conversions_index.title_6a5dea7dbf9c') : t('production.conversions_index.title_9dca4a269a6b')" :description="t('production.conversions_index.description_8f2d5e5f1771')" :ui="{ content: 'max-w-[500px]', description: 'sr-only' }">
      <template #body>
        <div class="form">
          <UFormField :label="t('production.conversions_index.label_1eab99853e63')" required>
            <USelectMenu v-model="conversionForm.materialTypeId" :items="materialTypes" value-key="id" label-key="name" :placeholder="t('production.conversions_index.placeholder_656b207c73ef')" class="w-full" />
          </UFormField>
          <UFormField :label="t('production.conversions_index.label_0b3894ed2a38')" required>
            <USelectMenu v-model="conversionForm.productTypeId" :items="productTypes" value-key="id" label-key="name" :placeholder="t('production.conversions_index.placeholder_9cc452bbfdbe')" class="w-full" />
          </UFormField>
          <UFormField :label="t('production.conversions_index.label_3f6119764db5')" required help="0-1之间的小数，如0.85表示85%">
            <UInputNumber v-model="conversionForm.conversionRate" :min="0" :max="1" :step="0.01" :format-options="{ minimumFractionDigits: 2, maximumFractionDigits: 2 }" :increment="false" :decrement="false" class="w-full" />
          </UFormField>
          <UFormField :label="t('production.conversions_index.label_95c52b9d8ede')">
            <UInputNumber v-model="conversionForm.wastageRate" :min="0" :max="1" :step="0.01" :format-options="{ minimumFractionDigits: 2, maximumFractionDigits: 2 }" :increment="false" :decrement="false" class="w-full" />
          </UFormField>
          <UFormField :label="t('production.conversions_index.label_daede9881787')">
            <UTextarea v-model="conversionForm.notes" :rows="3" class="w-full" />
          </UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="dialogVisible = false">{{ t('production.conversions_index.action_2cd0f3be8738') }}</UButton>
        <UButton :loading="dialogLoading" data-testid="conversion-submit" @click="submitForm">{{ t('production.conversions_index.action_fac2a67ad878') }}</UButton>
      </template>
    </UModal>

    <UModal v-model:open="deleteVisible" :title="t('production.conversions_index.title_ed4ee10aba4e')" :description="t('production.conversions_index.description_a3ea3c17b401')" :ui="{ content: 'max-w-[440px]', description: 'sr-only' }">
      <template #body>
        <p class="confirm">{{ t('production.conversions_index.text_a7caaf8ee312') }}</p>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="deleteVisible = false">{{ t('production.conversions_index.action_2cd0f3be8738') }}</UButton>
        <UButton color="error" :loading="deleting" @click="doDelete">{{ t('production.conversions_index.action_2f9daa828907') }}</UButton>
      </template>
    </UModal>
  </div>
</template>

<style scoped>
.page-wrapper { padding: var(--cs-space-4); }
.row-actions { display: flex; gap: var(--cs-space-1); }
.form { display: flex; flex-direction: column; gap: var(--cs-space-3); }
.pagination-wrapper { display: flex; justify-content: flex-end; align-items: center; gap: var(--cs-space-3); padding: var(--cs-space-3) var(--cs-space-5); border-top: 1px solid var(--cs-border); }
.total { color: var(--cs-muted); font-size: var(--cs-font); }
.confirm { margin: 0; color: var(--cs-text); }
</style>
